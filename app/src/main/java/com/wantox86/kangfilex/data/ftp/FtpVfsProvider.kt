package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.model.displayUri
import com.wantox86.kangfilex.domain.vfs.AbortIoOnCancel
import com.wantox86.kangfilex.domain.vfs.AbortableStream
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.RecursionDepthExceededException
import com.wantox86.kangfilex.domain.vfs.RecursionLimits
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.net.ftp.FTPConnectionClosedException
import java.io.Closeable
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
import kotlin.coroutines.coroutineContext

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

    /** Percobaan connect yang sedang blocking; diputus oleh [disconnect]. */
    private val pendingConnects = ConcurrentHashMap.newKeySet<FtpAbortSignal>()

    override suspend fun connect(): Result<Unit> = withContext(ioDispatcher) {
        runCatchingSafe {
            ensureOpen()
            val job = currentCoroutineContext().job
            controlMutex.withLock {
                connectLocked(job)
            }
            Unit
        }
    }

    override suspend fun disconnect() {
        closed.set(true)
        withContext(ioDispatcher) {
            // Lepas connect yang menggantung (server mati) supaya mutex tidak tertahan sampai connect timeout.
            pendingConnects.toList().forEach { it.abort() }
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
        return openDedicatedStream { dedicated ->
            FtpInputStream(dedicated.retrieveStream(normalized), dedicated, ownsConnection = true)
        }
    }

    override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream {
        ensureOpen()
        val normalized = normalizePath(path)
        if (normalized == "/") {
            throw IOException("Tidak dapat menulis ke root sebagai file")
        }
        return openDedicatedStream { dedicated ->
            val rawStream = dedicated.storeStream(normalized, overwrite)
            FtpOutputStream(rawStream, dedicated, ownsConnection = true, path = normalized)
        }
    }

    /**
     * Membuka koneksi terdedikasi lalu stream-nya. Pembatalan coroutine memutus koneksi itu (juga saat masih
     * connect/login atau menunggu balasan 150), tidak menunggu timeout kontrol.
     */
    private suspend fun <S> openDedicatedStream(open: (FtpConnection) -> S): S
        where S : Closeable, S : AbortableStream {
        var opened: S? = null
        try {
            return withContext(ioDispatcher) {
                val job = coroutineContext.job
                try {
                    val dedicated = openDedicatedConnection(job)
                    try {
                        abortingOnCancel(job, dedicated::abort) { open(dedicated).also { opened = it } }
                    } catch (t: Throwable) {
                        runCatching { dedicated.close() }
                        throw t
                    }
                } catch (t: Throwable) {
                    job.ensureActive() // galat akibat diputus paksa = pembatalan, bukan kegagalan
                    throw t
                }
            }
        } catch (e: CancellationException) {
            // Dibatalkan setelah stream jadi tetapi sebelum sampai ke pemanggil: jangan bocorkan koneksi.
            opened?.let { stream ->
                runCatching { stream.abort() }
                runCatching { stream.close() }
            }
            throw e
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
        val job = coroutineContext.job
        val abortable = coroutineContext[AbortIoOnCancel.Key] != null
        // Hanya berjalan sambil memegang controlMutex, jadi yang diputus pasti koneksi milik operasi ini.
        fun <R> guarded(conn: FtpConnection, io: () -> R): R =
            if (abortable) abortingOnCancel(job, conn::abort, io) else io()

        controlMutex.withLock {
            ensureOpen()
            var justReconnected = false
            val existing = control
            val active = if (existing != null &&
                guarded(existing) { runCatching { existing.isAlive() }.getOrDefault(false) }
            ) {
                existing
            } else {
                if (abortable) job.ensureActive()
                justReconnected = true
                connectLocked(job)
            }
            try {
                guarded(active) { block(active) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (abortable) job.ensureActive() // sengaja diputus: jangan reconnect/ulang
                if (!justReconnected && !closed.get() && isConnectionDrop(e)) {
                    val fresh = connectLocked(job)
                    guarded(fresh) { block(fresh) }
                } else {
                    throw e
                }
            }
        }
    }

    /**
     * Menjalankan I/O blocking [io]; bila [job] dibatalkan selagi berjalan, [abort] dipanggil. Setelah [io]
     * selesai, [abort] dijamin tidak akan dipanggil lagi (koneksi aman dipakai operasi berikutnya).
     */
    @OptIn(InternalCoroutinesApi::class)
    private fun <T> abortingOnCancel(job: Job, abort: () -> Unit, io: () -> T): T {
        val lock = Any()
        var running = true
        val handle = job.invokeOnCompletion(onCancelling = true) { cause ->
            if (cause != null) synchronized(lock) { if (running) runCatching(abort) }
        }
        try {
            return io()
        } finally {
            synchronized(lock) { running = false }
            handle.dispose()
        }
    }

    private fun connectLocked(job: Job): FtpConnection {
        ensureOpen()
        val old = control
        control = null
        if (old != null) {
            // Logout ke server yang diam juga blocking; ikut bisa diputus.
            abortingOnCancel(job, old::abort) { runCatching { old.close() } }
        }
        val fresh = openRawConnection(job)
        if (closed.get()) {
            runCatching { fresh.close() }
            throw IOException(CLOSED_MESSAGE)
        }
        control = fresh
        return fresh
    }

    private fun openDedicatedConnection(job: Job): FtpConnection {
        ensureOpen()
        val raw = openRawConnection(job)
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

    /** Connect + login. Diputus bila [job] dibatalkan atau provider [disconnect]. */
    private fun openRawConnection(job: Job): FtpConnection {
        ensureOpen()
        validateConfig()
        val signal = FtpAbortSignal()
        pendingConnects.add(signal)
        val conn = try {
            ensureOpen() // disconnect() bisa menyapu pendingConnects tepat sebelum add di atas
            abortingOnCancel(job, signal::abort) { connector.open(config, secret, signal) }
        } catch (e: Throwable) {
            ensureOpen()
            when (e) {
                is VfsConnectionException, is CancellationException -> throw e
                else -> throw VfsConnectionException(
                    kind = ConnectionErrorKind.UNKNOWN,
                    message = VfsConnectionException.defaultMessage(ConnectionErrorKind.UNKNOWN),
                    cause = sanitizeCause(e)
                )
            }
        } finally {
            pendingConnects.remove(signal)
        }
        if (closed.get() || signal.isAborted) {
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
