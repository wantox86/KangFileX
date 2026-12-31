package com.wantox86.kangfilex.data.smb

import com.wantox86.kangfilex.domain.thumbnail.RemoteFile
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Satu koneksi SMB khusus streaming per server, dipakai bersama semua fd. Terpisah dari sesi transfer/listing
 * dan thumbnail.
 *
 * Aturan login (mencegah lockout):
 * - connect diserialkan; yang menunggu connect yang gagal ikut gagal, tidak mencoba sendiri;
 * - login ditolak / konfigurasi salah / sebab tak dikenal: tidak pernah dicoba lagi selama provider hidup;
 * - gangguan jaringan: [maxFailures] kegagalan beruntun lalu jeda [cooldownMs];
 * - paling banyak [maxConnects] connect per [windowMs].
 */
class SmbStreamPool(
    private val connect: () -> SmbThumbnailSession,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val lingerMs: Long = 60_000,
    private val cooldownMs: Long = 60_000,
    private val windowMs: Long = 5 * 60_000,
    private val maxConnects: Int = 8,
    private val maxFailures: Int = 3,
    private val schedule: (Long, () -> Unit) -> Unit = { delay, action ->
        scheduler.schedule(action, delay, TimeUnit.MILLISECONDS)
    },
    private val closeAsync: (Closeable) -> Unit = { target ->
        thread(name = "smb-stream-close", isDaemon = true) { runCatching { target.close() } }
    }
) {
    private class Shared(val session: SmbThumbnailSession) {
        var refs = 0
        var idleGeneration = 0
    }

    private val connectLock = Any()
    private val stateLock = Any()
    private var current: Shared? = null
    private var failures = 0
    private var failureGeneration = 0
    private var lastError: IOException? = null
    private var permanent = false
    private var notBefore = 0L
    private val connectTimes = ArrayList<Long>()
    private val closeListeners = ArrayList<() -> Unit>()

    @Volatile
    var isClosed = false
        private set

    @Throws(IOException::class)
    fun open(path: String): RemoteFile {
        var retried = false
        while (true) {
            val shared = acquire()
            val file = try {
                shared.session.open(path)
            } catch (e: Exception) {
                val broken = isBroken(shared, e)
                if (broken) discard(shared)
                release(shared)
                // Koneksi lama sudah diputus server: sambung ulang satu kali.
                if (broken && !retried) {
                    retried = true
                    continue
                }
                throw e as? IOException ?: IOException("File tidak bisa dibuka di server", e)
            }
            return Handle(shared, file)
        }
    }

    private inner class Handle(private val shared: Shared, private val file: RemoteFile) : RemoteFile {
        private val closed = AtomicBoolean(false)

        override fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int =
            try {
                file.read(fileOffset, buffer, offset, length)
            } catch (e: Exception) {
                if (isBroken(shared, e)) discard(shared)
                throw e
            }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            // Di thread lain: close handle bisa menunggu server yang mati. Sesi yang dibuang sudah menutupnya.
            if (synchronized(stateLock) { current === shared }) closeAsync(Closeable { file.close() })
            release(shared)
        }
    }

    private fun isBroken(shared: Shared, error: Throwable): Boolean =
        !shared.session.isConnected || (!isInterrupt(error) && SmbThumbnailChannel.isChannelError(error))

    /** smbj membungkus interrupt menjadi error transport; itu bukan tanda koneksinya rusak. */
    private fun isInterrupt(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(16).any { it is InterruptedException }

    private fun acquire(): Shared {
        val generation = synchronized(stateLock) {
            reuseLocked()?.let { return it }
            failureGeneration
        }
        synchronized(connectLock) {
            synchronized(stateLock) {
                reuseLocked()?.let { return it }
                if (failureGeneration != generation || now() < notBefore) throw lastError ?: unavailable()
                val time = now()
                connectTimes.removeAll { time - it >= windowMs }
                if (connectTimes.size >= maxConnects) {
                    throw IOException("Terlalu sering menyambung ulang, coba lagi beberapa menit lagi")
                }
                connectTimes.add(time)
            }
            // Di luar stateLock: close() tidak boleh ikut menunggu connect yang macet.
            val session = try {
                connect()
            } catch (e: Exception) {
                throw synchronized(stateLock) { registerFailureLocked(e) }
            }
            synchronized(stateLock) {
                if (isClosed) {
                    closeAsync(session)
                    throw closedError()
                }
                failures = 0
                lastError = null
                return Shared(session).also {
                    it.refs = 1
                    current = it
                }
            }
        }
    }

    private fun reuseLocked(): Shared? {
        if (isClosed) throw closedError()
        if (permanent) throw lastError ?: unavailable()
        val shared = current ?: return null
        if (!shared.session.isConnected) {
            current = null
            closeAsync(shared.session)
            return null
        }
        shared.refs++
        shared.idleGeneration++
        return shared
    }

    private fun registerFailureLocked(error: Exception): IOException {
        val kind = (error as? VfsConnectionException)?.kind
        val failure = error as? VfsConnectionException
            ?: IOException("Gagal menyambung untuk streaming", error)
        // Dibatalkan, bukan ditolak: tidak dihitung, tidak permanen, yang antre boleh mencoba sendiri.
        if (isInterrupt(error)) return failure
        failureGeneration++
        lastError = failure
        if (kind == ConnectionErrorKind.TIMEOUT || kind == ConnectionErrorKind.UNREACHABLE) {
            if (++failures >= maxFailures) {
                failures = 0
                notBefore = now() + cooldownMs
            }
        } else {
            permanent = true
        }
        return failure
    }

    private fun release(shared: Shared) {
        val generation = synchronized(stateLock) {
            if (--shared.refs > 0 || current !== shared) return
            ++shared.idleGeneration
        }
        schedule(lingerMs) {
            synchronized(stateLock) {
                if (current === shared && shared.refs == 0 && shared.idleGeneration == generation) {
                    current = null
                    closeAsync(shared.session)
                }
            }
        }
    }

    private fun discard(shared: Shared) = synchronized(stateLock) {
        if (current === shared) {
            current = null
            closeAsync(shared.session)
        }
    }

    fun addCloseListener(listener: () -> Unit) {
        synchronized(stateLock) {
            if (!isClosed) {
                closeListeners.add(listener)
                return
            }
        }
        listener()
    }

    /** Tidak pernah blocking. */
    fun close() {
        val listeners = synchronized(stateLock) {
            if (isClosed) return
            isClosed = true
            current?.let { closeAsync(it.session) }
            current = null
            closeListeners.toList().also { closeListeners.clear() }
        }
        listeners.forEach { it() }
    }

    private fun closedError() = IOException("Server sudah diputus")

    private fun unavailable() = IOException("Streaming tidak tersedia untuk server ini")

    private companion object {
        val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "smb-stream-linger").apply { isDaemon = true }
        }
    }
}
