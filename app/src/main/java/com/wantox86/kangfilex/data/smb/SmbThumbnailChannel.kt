package com.wantox86.kangfilex.data.smb

import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.thumbnail.RemoteFile
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailTransientException
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import java.io.Closeable
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/** Sesi SMB khusus thumbnail: koneksi TCP sendiri, hanya baca. */
interface SmbThumbnailSession : Closeable {
    val isConnected: Boolean

    /** [path] relatif terhadap root share, pemisah '/'. */
    fun open(path: String): RemoteFile
}

fun interface SmbThumbnailConnector {
    fun connect(config: ServerConfig, secret: String?): SmbThumbnailSession
}

/**
 * Pemilik koneksi thumbnail. Terpisah dari sesi transfer/listing sehingga timeout atau putus di sini tidak
 * pernah menyentuh sesi utama.
 *
 * Aturan login (mencegah lockout):
 * - login ditolak / konfigurasi salah / sebab tak dikenal: tidak pernah dicoba lagi selama provider ini hidup;
 * - gangguan jaringan: jeda [retryDelayMs], menyerah setelah [maxFailures] kegagalan beruntun;
 * - sambung ulang setelah putus tidak lebih sering dari [minReconnectMs].
 */
class SmbThumbnailChannel(
    private val connect: () -> SmbThumbnailSession,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val retryDelayMs: Long = 30_000,
    private val minReconnectMs: Long = 10_000,
    private val maxFailures: Int = 3,
    private val closeAsync: (Closeable) -> Unit = { target ->
        thread(name = "smb-thumb-close", isDaemon = true) { runCatching { target.close() } }
    }
) {
    private val connectLock = Any()
    private val stateLock = Any()
    private var session: SmbThumbnailSession? = null
    private var closed = false
    private var disabled = false
    private var failures = 0
    private var notBefore = 0L

    fun acquire(): SmbThumbnailSession = synchronized(connectLock) {
        synchronized(stateLock) {
            if (closed || disabled) throw ThumbnailTransientException("thumbnail nonaktif untuk server ini")
            session?.let { current ->
                if (current.isConnected) return current
                session = null
                closeAsync(current)
            }
            if (now() < notBefore) throw ThumbnailTransientException("menunggu sebelum menyambung lagi")
        }
        // Di luar stateLock: close() tidak boleh ikut menunggu connect yang macet.
        val fresh = try {
            connect()
        } catch (e: Exception) {
            synchronized(stateLock) {
                val kind = (e as? VfsConnectionException)?.kind
                if (kind == ConnectionErrorKind.TIMEOUT || kind == ConnectionErrorKind.UNREACHABLE) {
                    registerFailure()
                } else {
                    disabled = true
                }
            }
            // Tanpa cause: pesan pustaka tidak perlu ikut ke mana pun.
            throw ThumbnailTransientException("sambungan thumbnail gagal")
        }
        synchronized(stateLock) {
            if (closed) {
                closeAsync(fresh)
                throw ThumbnailTransientException("provider sudah ditutup")
            }
            session = fresh
            notBefore = now() + minReconnectMs
        }
        fresh
    }

    fun succeeded() = synchronized(stateLock) { failures = 0 }

    /** Buang sesi yang macet/putus. Kegagalan sesi yang sudah dibuang tidak dihitung dua kali. */
    fun failed(broken: SmbThumbnailSession) = synchronized(stateLock) {
        if (session !== broken) return
        session = null
        closeAsync(broken)
        registerFailure()
    }

    private fun registerFailure() {
        failures++
        notBefore = now() + retryDelayMs
        if (failures >= maxFailures) disabled = true
    }

    /** Tidak pernah blocking. */
    fun close() {
        synchronized(stateLock) {
            closed = true
            session?.let(closeAsync)
            session = null
        }
    }

    companion object {
        /** Timeout atau transport rusak (dibanding error milik satu berkas, mis. akses ditolak). */
        fun isChannelError(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.take(16).any {
                it is TimeoutException || it is java.net.SocketException || it is java.net.SocketTimeoutException ||
                    it is com.hierynomus.protocol.transport.TransportException
            }
    }
}
