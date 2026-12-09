package com.wantox86.kangfilex.data.sftp

import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.model.displayUri
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * `VfsProvider` SFTP. Satu sesi SSH bersama; kanal kontrol untuk listing/mutasi dan SATU kanal terdedikasi per
 * stream baca/tulis (kanal JSch tak boleh dipakai bersamaan dengan stream terbuka). Sesi/kanal yang putus
 * dibuka ulang otomatis (maks satu retry per operasi), tanpa loop tak berujung.
 *
 * Path memakai `/` dan UTF-8; segmen `..` ditolak. Berbeda dengan FTP, `\\` TIDAK dianggap pemisah (di Unix
 * adalah karakter nama file yang sah).
 */
class SftpVfsProvider(
    private val config: ServerConfig,
    @Volatile private var secret: String?,
    private val connector: SftpConnector,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : VfsProvider {

    override val providerId: String = config.id

    private val closed = AtomicBoolean(false)
    private val mutex = Mutex()
    private var session: SftpSessionHandle? = null
    private var control: SftpChannel? = null
    private val dedicated = ConcurrentHashMap.newKeySet<SftpChannel>()

    override suspend fun connect(): Result<Unit> = withContext(ioDispatcher) {
        runCatchingSafe {
            ensureOpen()
            mutex.withLock {
                // Interruptible: pembatalan menginterupsi thread yang menunggu konfirmasi TOFU/jaringan.
                runInterruptible(ioDispatcher) { ensureControlLocked(forceReconnect = false) }
            }
            Unit
        }
    }

    override suspend fun disconnect() {
        closed.set(true)
        withContext(ioDispatcher) {
            mutex.withLock {
                val c = control
                val s = session
                control = null
                session = null
                runCatching { c?.close() }
                runCatching { s?.close() }
            }
            val remaining = dedicated.toList()
            dedicated.clear()
            for (ch in remaining) runCatching { ch.close() }
            secret = null
        }
    }

    override suspend fun isConnected(): Boolean {
        if (closed.get()) return false
        return withContext(ioDispatcher) {
            mutex.withLock {
                if (closed.get()) return@withLock false
                runCatching { session?.isAlive() == true && control?.isAlive() == true }.getOrDefault(false)
            }
        }
    }

    override suspend fun listFiles(path: String): Result<List<VfsFile>> = runCatchingSafe {
        ensureOpen()
        val normalized = normalizePath(path)
        withControl { ch ->
            ch.list(normalized).map { e ->
                VfsFile(
                    name = e.name,
                    path = joinPath(normalized, e.name),
                    isDirectory = e.isDirectory,
                    size = e.size,
                    lastModified = e.lastModified,
                    providerId = providerId,
                    isSymlink = e.isSymlink
                )
            }
        }
    }

    override suspend fun openInputStream(path: String): InputStream {
        ensureOpen()
        val normalized = normalizePath(path)
        if (normalized == "/") throw IOException("Tidak dapat membuka root sebagai file")
        return withContext(ioDispatcher) {
            val ch = openDedicatedChannel()
            try {
                val raw = ch.openRead(normalized)
                SftpInputStream(raw, TrackedChannel(ch))
            } catch (t: Throwable) {
                runCatching { ch.close() }
                dedicated.remove(ch)
                throw t
            }
        }
    }

    override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream {
        ensureOpen()
        val normalized = normalizePath(path)
        if (normalized == "/") throw IOException("Tidak dapat menulis ke root sebagai file")
        return withContext(ioDispatcher) {
            val ch = openDedicatedChannel()
            try {
                val raw = ch.openWrite(normalized, overwrite)
                SftpOutputStream(raw, TrackedChannel(ch), normalized)
            } catch (t: Throwable) {
                runCatching { ch.close() }
                dedicated.remove(ch)
                throw t
            }
        }
    }

    override suspend fun createDirectory(path: String): Result<Unit> = runCatchingSafe {
        ensureOpen()
        val normalized = normalizePath(path)
        if (normalized == "/") throw IllegalArgumentException("Path tidak valid")
        withControl { ch ->
            if (ch.stat(normalized) != null) throw FileAlreadyExistsException(normalized)
            ch.mkdir(normalized)
        }
    }

    override suspend fun delete(path: String, recursive: Boolean): Result<Unit> = runCatchingSafe {
        ensureOpen()
        val normalized = normalizePath(path)
        if (normalized == "/") throw IllegalArgumentException("Root tidak dapat dihapus")
        withControl { ch ->
            val (parent, name) = splitParentAndName(normalized)
            val entry = ch.list(parent).firstOrNull { it.name == name }
                ?: throw FileNotFoundException("File atau folder tidak ditemukan: $normalized")
            when {
                entry.isSymlink || !entry.isDirectory -> ch.deleteFile(normalized)
                recursive -> deleteRecursively(ch, normalized)
                else -> {
                    if (ch.list(normalized).isNotEmpty()) throw IOException("Folder tidak kosong: $normalized")
                    ch.removeDir(normalized)
                }
            }
        }
    }

    override suspend fun rename(oldPath: String, newPath: String): Result<Unit> = runCatchingSafe {
        ensureOpen()
        val oldNorm = normalizePath(oldPath)
        val newNorm = normalizePath(newPath)
        if (oldNorm == "/" || newNorm == "/") throw IllegalArgumentException("Path tidak valid")
        withControl { ch -> ch.rename(oldNorm, newNorm) }
    }

    override suspend fun exists(path: String): Boolean {
        if (closed.get()) return false
        val normalized = normalizePath(path)
        if (normalized == "/") return true
        return try {
            withControl { ch -> ch.stat(normalized) != null }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
    }

    override fun toString(): String = "SftpVfsProvider(providerId=$providerId, uri=${config.displayUri()})"

    private fun deleteRecursively(ch: SftpChannel, dir: String) {
        for (child in ch.list(dir)) {
            val p = joinPath(dir, child.name)
            if (child.isSymlink || !child.isDirectory) ch.deleteFile(p) else deleteRecursively(ch, p)
        }
        ch.removeDir(dir)
    }

    private suspend fun <T> withControl(block: (SftpChannel) -> T): T = withContext(ioDispatcher) {
        ensureOpen()
        mutex.withLock {
            ensureOpen()
            var fresh = false
            var ch = control?.takeIf { session?.isAlive() == true && runCatching { it.isAlive() }.getOrDefault(false) }
            if (ch == null) {
                ch = runInterruptible(ioDispatcher) { ensureControlLocked(forceReconnect = true) }
                fresh = true
            }
            try {
                block(ch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (!fresh && !closed.get() && SftpErrors.isConnectionDrop(e)) {
                    block(runInterruptible(ioDispatcher) { ensureControlLocked(forceReconnect = true, dropSession = true) })
                } else {
                    throw e
                }
            }
        }
    }

    /**
     * Menjamin ada sesi hidup + kanal kontrol hidup. [forceReconnect] membuka ulang kanal kontrol; [dropSession]
     * (dipakai setelah galat koneksi) membuang sesi lama dan membuka sesi baru walau tampak hidup.
     */
    private fun ensureControlLocked(forceReconnect: Boolean, dropSession: Boolean = false): SftpChannel {
        ensureOpen()
        val existingSession = session
        val sessionOk = !dropSession && existingSession != null &&
            runCatching { existingSession.isAlive() }.getOrDefault(false)
        val existingControl = control
        if (!forceReconnect && sessionOk && existingControl != null &&
            runCatching { existingControl.isAlive() }.getOrDefault(false)
        ) {
            return existingControl
        }
        if (!sessionOk) {
            runCatching { control?.close() }
            control = null
            runCatching { existingSession?.close() }
            session = null
            session = openSession()
        } else {
            runCatching { control?.close() }
            control = null
        }
        val ch = try {
            session!!.openChannel()
        } catch (e: IOException) {
            // Sesi yang tampak hidup tapi gagal membuka kanal: buang dan buka ulang sekali.
            runCatching { session?.close() }
            session = openSession()
            session!!.openChannel()
        }
        if (closed.get()) {
            runCatching { ch.close() }
            throw IOException(CLOSED_MESSAGE)
        }
        control = ch
        return ch
    }

    private fun openSession(): SftpSessionHandle {
        validateConfig()
        val handle = try {
            connector.open(config, secret)
        } catch (e: VfsConnectionException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw VfsConnectionException(
                ConnectionErrorKind.UNKNOWN,
                VfsConnectionException.defaultMessage(ConnectionErrorKind.UNKNOWN),
                sanitizeCause(e)
            )
        }
        if (closed.get()) {
            runCatching { handle.close() }
            throw IOException(CLOSED_MESSAGE)
        }
        return handle
    }

    private suspend fun openDedicatedChannel(): SftpChannel = mutex.withLock {
        ensureOpen()
        val live = session?.takeIf { runCatching { it.isAlive() }.getOrDefault(false) }
        if (live == null) runInterruptible(ioDispatcher) { ensureControlLocked(forceReconnect = true) }
        val ch = try {
            session!!.openChannel()
        } catch (e: IOException) {
            runInterruptible(ioDispatcher) { ensureControlLocked(forceReconnect = true) }
            session!!.openChannel()
        }
        dedicated.add(ch)
        if (closed.get()) {
            runCatching { ch.close() }
            dedicated.remove(ch)
            throw IOException(CLOSED_MESSAGE)
        }
        ch
    }

    private inner class TrackedChannel(private val inner: SftpChannel) : SftpChannel by inner {
        override fun close() {
            try {
                inner.close()
            } finally {
                dedicated.remove(inner)
            }
        }
    }

    private fun ensureOpen() {
        if (closed.get()) throw IOException(CLOSED_MESSAGE)
    }

    private fun validateConfig() {
        if (config.host.isBlank()) {
            throw VfsConnectionException(ConnectionErrorKind.CONFIG_INVALID, "Host server belum diisi")
        }
    }

    private fun sanitizeCause(error: Throwable): Throwable? {
        val s = secret
        if (!s.isNullOrEmpty() && error.message?.contains(s) == true) return null
        return error
    }

    internal fun normalizePath(rawPath: String): String = SftpPaths.normalize(rawPath)

    private fun splitParentAndName(normalized: String): Pair<String, String> {
        val i = normalized.lastIndexOf('/')
        val parent = if (i <= 0) "/" else normalized.substring(0, i)
        return parent to normalized.substring(i + 1)
    }

    private fun joinPath(parent: String, child: String): String =
        if (parent == "/") "/$child" else "$parent/$child"

    private inline fun <T> runCatchingSafe(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

    private companion object {
        private const val CLOSED_MESSAGE = "Provider sudah ditutup"
    }
}

internal object SftpPaths {
    /** Menormalkan ke path absolut berpemisah `/`, menolak segmen `..`; `\\` dipertahankan sebagai karakter nama. */
    fun normalize(rawPath: String): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return "/"
        val raw = trimmed.split('/')
        if (raw.any { it == ".." }) throw IllegalArgumentException("Path tidak valid")
        val segs = raw.filter { it.isNotEmpty() && it != "." }
        if (segs.isEmpty()) return "/"
        return "/" + segs.joinToString("/")
    }
}
