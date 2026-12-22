package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.model.displayUri
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.RecursionDepthExceededException
import com.wantox86.kangfilex.domain.vfs.RecursionLimits
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.net.ftp.FTPConnectionClosedException
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class FtpVfsProvider(
    private val config: ServerConfig,
    @Volatile private var secret: String?,
    private val connector: FtpConnector = CommonsNetFtpConnector(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : VfsProvider {

    override val providerId: String = config.id

    private val closed = AtomicBoolean(false)
    private val controlMutex = Mutex()
    @Volatile
    private var control: FtpConnection? = null
    private val dedicatedConnections = ConcurrentHashMap.newKeySet<FtpConnection>()

    /** Naik tiap [abortInFlightOperations]; dipakai [withControl] agar tidak mengulang operasi yang sengaja diputus. */
    private val abortEpoch = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * Putus paksa koneksi kontrol yang sedang dipakai (tanpa menunggu mutex): read blocking langsung gagal
     * sehingga [controlMutex] terlepas cepat. Koneksi yang diputus ber-`isAlive() == false`, jadi operasi
     * berikutnya di [withControl] membuka koneksi baru. Operasi yang diputus tidak di-retry.
     */
    override fun abortInFlightOperations() {
        abortEpoch.incrementAndGet()
        val conn = control ?: return
        runCatching { conn.abort() }
    }

    override suspend fun connect(): Result<Unit> = withContext(ioDispatcher) {
        runCatchingSafe {
            ensureOpen()
            controlMutex.withLock {
                connectLocked()
            }
            Unit
        }
    }

    override suspend fun disconnect() {
        closed.set(true)
        withContext(ioDispatcher) {
            controlMutex.withLock {
                val old = control
                control = null
                if (old != null) {
                    runCatching { old.close() }
                }
            }
            val remainingDedicated = dedicatedConnections.toList()
            dedicatedConnections.clear()
            for (conn in remainingDedicated) {
                runCatching { conn.close() }
            }
            secret = null
        }
    }

    override suspend fun isConnected(): Boolean {
        if (closed.get()) return false
        return withContext(ioDispatcher) {
            if (closed.get()) return@withContext false
            controlMutex.withLock {
                if (closed.get()) return@withLock false
                val conn = control ?: return@withLock false
                runCatching { conn.isAlive() }.getOrDefault(false)
            }
        }
    }

    override suspend fun listFiles(path: String): Result<List<VfsFile>> = runCatchingSafe {
        ensureOpen()
        val normalized = normalizePath(path)
        withControl { conn ->
            conn.list(normalized).map { entry ->
                VfsFile(
                    name = entry.name,
                    path = joinPath(normalized, entry.name),
                    isDirectory = entry.isDirectory,
                    size = entry.size,
                    lastModified = entry.lastModified,
                    providerId = providerId,
                    isSymlink = entry.isSymlink,
                    childDirCount = null,
                    childFileCount = null
                )
            }
        }
    }

    override suspend fun openInputStream(path: String): InputStream {
        ensureOpen()
        val normalized = normalizePath(path)
        if (normalized == "/") {
            throw IOException("Tidak dapat membuka root sebagai file")
        }
        return withContext(ioDispatcher) {
            val dedicated = openDedicatedConnection()
            try {
                val rawStream = dedicated.retrieveStream(normalized)
                FtpInputStream(rawStream, dedicated, ownsConnection = true)
            } catch (t: Throwable) {
                runCatching { dedicated.close() }
                throw t
            }
        }
    }

    override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream {
        ensureOpen()
        val normalized = normalizePath(path)
        if (normalized == "/") {
            throw IOException("Tidak dapat menulis ke root sebagai file")
        }
        return withContext(ioDispatcher) {
            val dedicated = openDedicatedConnection()
            try {
                val rawStream = dedicated.storeStream(normalized, overwrite)
                FtpOutputStream(rawStream, dedicated, ownsConnection = true, path = normalized)
            } catch (t: Throwable) {
                runCatching { dedicated.close() }
                throw t
            }
        }
    }

    override suspend fun createDirectory(path: String): Result<Unit> = runCatchingSafe {
        ensureOpen()
        val normalized = normalizePath(path)
        if (normalized == "/") {
            throw IllegalArgumentException("Path tidak valid")
        }
        withControl { conn ->
            if (conn.exists(normalized)) {
                throw FileAlreadyExistsException(normalized)
            }
            conn.mkdir(normalized)
        }
    }

    override suspend fun delete(path: String, recursive: Boolean): Result<Unit> = runCatchingSafe {
        ensureOpen()
        val normalized = normalizePath(path)
        if (normalized == "/") {
            throw IllegalArgumentException("Root tidak dapat dihapus")
        }
        withControl { conn ->
            val (parent, name) = splitParentAndName(normalized)
            val entry = conn.list(parent).firstOrNull { it.name == name }
                ?: throw FileNotFoundException("File atau folder tidak ditemukan: $normalized")

            if (entry.isSymlink || !entry.isDirectory) {
                conn.deleteFile(normalized)
            } else if (recursive) {
                RecursionLimits.verifyDepth(normalized) { d ->
                    conn.list(d).filter { !it.isSymlink && it.isDirectory }.map { joinPath(d, it.name) }
                }
                deleteDirectoryRecursively(conn, normalized, depth = 0)
            } else {
                val children = conn.list(normalized)
                if (children.isNotEmpty()) {
                    throw IOException("Folder tidak kosong: $normalized")
                }
                conn.removeDir(normalized)
            }
        }
    }

    override suspend fun rename(oldPath: String, newPath: String): Result<Unit> = runCatchingSafe {
        ensureOpen()
        val oldNorm = normalizePath(oldPath)
        val newNorm = normalizePath(newPath)
        if (oldNorm == "/" || newNorm == "/") {
            throw IllegalArgumentException("Path tidak valid")
        }
        withControl { conn ->
            conn.rename(oldNorm, newNorm)
        }
    }

    override suspend fun exists(path: String): Boolean {
        if (closed.get()) return false
        val normalized = normalizePath(path)
        if (normalized == "/") return true
        return try {
            withControl { conn ->
                conn.exists(normalized)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
    }

    override suspend fun existsStrict(path: String): Boolean {
        if (closed.get()) throw java.io.IOException("Koneksi FTP sudah ditutup")
        val normalized = normalizePath(path)
        if (normalized == "/") return true
        return withControl { conn -> conn.exists(normalized) }
    }

    override fun toString(): String =
        "FtpVfsProvider(providerId=$providerId, uri=${config.displayUri()})"

    private fun deleteDirectoryRecursively(conn: FtpConnection, dirPath: String, depth: Int) {
        if (depth >= RecursionLimits.MAX_DEPTH) throw RecursionDepthExceededException()
        val children = conn.list(dirPath)
        for (child in children) {
            val childPath = joinPath(dirPath, child.name)
            if (child.isSymlink || !child.isDirectory) {
                conn.deleteFile(childPath)
            } else {
                deleteDirectoryRecursively(conn, childPath, depth + 1)
            }
        }
        conn.removeDir(dirPath)
    }

    private suspend fun <T> withControl(block: (FtpConnection) -> T): T = withContext(ioDispatcher) {
        ensureOpen()
        controlMutex.withLock {
            ensureOpen()
            var justReconnected = false
            val epochAtStart = abortEpoch.get()
            val existing = control
            val active = if (existing != null && runCatching { existing.isAlive() }.getOrDefault(false)) {
                existing
            } else {
                justReconnected = true
                connectLocked()
            }
            try {
                block(active)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (abortEpoch.get() != epochAtStart) {
                    throw e // sengaja diputus (batas waktu cleanup): jangan reconnect/ulang
                } else if (!justReconnected && !closed.get() && isConnectionDrop(e)) {
                    val fresh = connectLocked()
                    block(fresh)
                } else {
                    throw e
                }
            }
        }
    }

    private fun connectLocked(): FtpConnection {
        ensureOpen()
        val old = control
        control = null
        if (old != null) {
            runCatching { old.close() }
        }
        val fresh = openRawConnection()
        if (closed.get()) {
            runCatching { fresh.close() }
            throw IOException(CLOSED_MESSAGE)
        }
        control = fresh
        return fresh
    }

    private fun openDedicatedConnection(): FtpConnection {
        ensureOpen()
        val raw = openRawConnection()
        val tracked = TrackedFtpConnection(raw) { conn ->
            dedicatedConnections.remove(conn)
        }
        dedicatedConnections.add(tracked)
        if (closed.get()) {
            runCatching { tracked.close() }
            throw IOException(CLOSED_MESSAGE)
        }
        return tracked
    }

    private fun openRawConnection(): FtpConnection {
        ensureOpen()
        validateConfig()
        val conn = try {
            connector.open(config, secret)
        } catch (e: VfsConnectionException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw VfsConnectionException(
                kind = ConnectionErrorKind.UNKNOWN,
                message = VfsConnectionException.defaultMessage(ConnectionErrorKind.UNKNOWN),
                cause = sanitizeCause(e)
            )
        }
        if (closed.get()) {
            runCatching { conn.close() }
            throw IOException(CLOSED_MESSAGE)
        }
        return conn
    }

    private fun ensureOpen() {
        if (closed.get()) {
            throw IOException(CLOSED_MESSAGE)
        }
    }

    private class TrackedFtpConnection(
        private val inner: FtpConnection,
        private val onClose: (FtpConnection) -> Unit
    ) : FtpConnection by inner {
        override fun close() {
            try {
                inner.close()
            } finally {
                onClose(this)
            }
        }
    }

    private companion object {
        private const val CLOSED_MESSAGE = "Provider sudah ditutup"
        private val PATH_SEPARATOR_REGEX = Regex("[/\\\\]+")
    }

    private fun validateConfig() {
        if (config.host.isBlank()) {
            throw VfsConnectionException(
                ConnectionErrorKind.CONFIG_INVALID,
                "Host server belum diisi"
            )
        }
    }

    private fun sanitizeCause(error: Throwable): Throwable? {
        val s = secret
        if (!s.isNullOrEmpty() && error.message?.contains(s) == true) {
            return null
        }
        return error
    }

    internal fun isConnectionDrop(e: Throwable): Boolean {
        if (e is FileNotFoundException || e is FileAlreadyExistsException) return false
        return e is SocketException ||
            e is EOFException ||
            e is SocketTimeoutException ||
            e is FTPConnectionClosedException
    }

    /**
     * Menormalkan [rawPath] menjadi path FTP absolut berpemisah `/` dan menolak segmen `..`.
     *
     * Karakter `\` ikut diperlakukan sebagai pemisah path (sama seperti `/` lewat
     * [PATH_SEPARATOR_REGEX]) demi keamanan, karena server FTP Windows/IIS memperlakukan `\`
     * sebagai pemisah direktori sehingga dapat memicu path traversal bila dibiarkan lolos.
     * Konsekuensinya, file pada server Unix yang namanya memuat karakter `\` tidak dapat
     * diakses lewat jalur ini. Ini adalah batasan sadar yang tidak diubah di sini dan dicatat
     * untuk Phase berikutnya bila diperlukan.
     */
    private fun normalizePath(rawPath: String): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return "/"
        val rawSegments = trimmed.split(PATH_SEPARATOR_REGEX)
        if (rawSegments.any { it == ".." }) {
            throw IllegalArgumentException("Path tidak valid")
        }
        val segments = rawSegments.filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty()) return "/"
        return "/" + segments.joinToString("/")
    }

    private fun splitParentAndName(normalizedPath: String): Pair<String, String> {
        val lastSlash = normalizedPath.lastIndexOf('/')
        val parent = if (lastSlash <= 0) "/" else normalizedPath.substring(0, lastSlash)
        val name = normalizedPath.substring(lastSlash + 1)
        return parent to name
    }

    private fun joinPath(parent: String, childName: String): String {
        return if (parent == "/") "/$childName" else "$parent/$childName"
    }

    private inline fun <T> runCatchingSafe(block: () -> T): Result<T> {
        return try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }
}
