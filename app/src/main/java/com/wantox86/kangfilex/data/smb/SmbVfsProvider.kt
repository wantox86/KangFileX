package com.wantox86.kangfilex.data.smb

import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.model.displayUri
import com.wantox86.kangfilex.domain.stream.RemoteStreamSource
import com.wantox86.kangfilex.domain.thumbnail.RemoteFile
import com.wantox86.kangfilex.domain.thumbnail.RemoteThumbnailSource
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailTransientException
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.atomic.AtomicBoolean

class SmbVfsProvider(
    private val config: ServerConfig,
    @Volatile private var secret: String?,
    private val connector: SmbSessionConnector = SmbjSessionConnector(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    thumbnailConnector: SmbThumbnailConnector = SmbjThumbnailConnector(),
    private val streamConnector: SmbThumbnailConnector = SmbjThumbnailConnector(soTimeoutSeconds = 0)
) : VfsProvider, RemoteThumbnailSource, RemoteStreamSource {

    private val streams = java.util.Collections.synchronizedSet(HashSet<SmbThumbnailSession>())

    /** Koneksi baru per stream, terpisah dari transfer dan thumbnail; [RemoteFile.close] menutup koneksinya. */
    override fun openStream(path: String): RemoteFile {
        ensureOpen()
        val relPath = toRelativePath(path)
        require(relPath.isNotEmpty()) { "Path tidak valid" }
        val session = streamConnector.connect(config, secret)
        val file = try {
            session.open(relPath)
        } catch (e: Exception) {
            runCatching { session.close() }
            throw e
        }
        streams.add(session)
        if (closed.get()) {
            streams.remove(session)
            runCatching { session.close() }
            throw IOException("Koneksi server sudah ditutup")
        }
        return object : RemoteFile {
            override fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int =
                file.read(fileOffset, buffer, offset, length)

            // Tutup koneksinya langsung: close handle bisa menunggu server yang mati.
            override fun close() {
                streams.remove(session)
                session.close()
            }
        }
    }

    override val providerId: String = config.id

    /** Windows/SMB membandingkan nama tanpa memedulikan huruf besar/kecil. */
    override val caseInsensitive: Boolean get() = true

    private val closed = AtomicBoolean(false)
    private val sessionMutex = Mutex()

    @Volatile
    private var currentSession: SmbShareSession? = null

    private val thumbnails = SmbThumbnailChannel({ thumbnailConnector.connect(config, secret) })

    override val thumbnailSourceId: String =
        "smb://${config.host.trim()}:${config.port}/${config.shareName?.trim().orEmpty()}#${config.id}"

    /** Lewat koneksi terpisah: tidak memakai [sessionMutex] maupun sesi utama. */
    override suspend fun <T> readForThumbnail(path: String, block: suspend (RemoteFile) -> T): T {
        val relPath = toRelativePath(path)
        require(relPath.isNotEmpty()) { "Path tidak valid" }
        val session = thumbnails.acquire()
        try {
            return session.open(relPath).use { block(it) }.also { thumbnails.succeeded() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!session.isConnected || SmbThumbnailChannel.isChannelError(e)) {
                thumbnails.failed(session)
                throw ThumbnailTransientException("koneksi thumbnail terputus")
            }
            throw e
        }
    }

    override suspend fun connect(): Result<Unit> = withContext(ioDispatcher) {
        runCatchingSafe {
            ensureOpen()
            sessionMutex.withLock {
                connectLocked()
            }
            Unit
        }
    }

    override suspend fun disconnect() {
        closed.set(true)
        thumbnails.close()
        val openStreams = synchronized(streams) { streams.toList().also { streams.clear() } }
        if (openStreams.isNotEmpty()) {
            kotlin.concurrent.thread(isDaemon = true) { openStreams.forEach { runCatching { it.close() } } }
        }
        withContext(ioDispatcher) {
            sessionMutex.withLock {
                val old = currentSession
                currentSession = null
                if (old != null) {
                    runCatching { old.close() }
                }
                secret = null
            }
        }
    }

    override suspend fun isConnected(): Boolean {
        if (closed.get()) return false
        val session = currentSession ?: return false
        return runCatching { session.isConnected }.getOrDefault(false)
    }

    override suspend fun listFiles(path: String): Result<List<VfsFile>> = runCatchingSafe {
        ensureOpen()
        val relPath = toRelativePath(path)
        withSession { session ->
            session.list(relPath).map { entry ->
                VfsFile(
                    name = entry.name,
                    path = joinProviderPath(relPath, entry.name),
                    isDirectory = entry.isDirectory,
                    size = entry.size,
                    lastModified = entry.lastModified,
                    providerId = providerId,
                    isSymlink = entry.isSymlink,
                    childDirCount = null,
                    childFileCount = null,
                    fileId = entry.fileId
                )
            }
        }
    }

    override suspend fun openInputStream(path: String): InputStream {
        ensureOpen()
        val relPath = toRelativePath(path)
        if (relPath.isEmpty()) {
            throw IOException("Tidak dapat membuka root share sebagai file")
        }
        return withSession { session ->
            session.openRead(relPath)
        }
    }

    override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream {
        ensureOpen()
        val relPath = toRelativePath(path)
        if (relPath.isEmpty()) {
            throw IOException("Tidak dapat menulis ke root share sebagai file")
        }
        return withSession { session ->
            session.openWrite(relPath, overwrite)
        }
    }

    override suspend fun createDirectory(path: String): Result<Unit> = runCatchingSafe {
        ensureOpen()
        val relPath = toRelativePath(path)
        if (relPath.isEmpty()) {
            throw IllegalArgumentException("Path tidak valid")
        }
        withSession { session ->
            if (session.exists(relPath)) {
                throw FileAlreadyExistsException("/$relPath")
            }
            session.mkdir(relPath)
        }
    }

    override suspend fun delete(path: String, recursive: Boolean): Result<Unit> = runCatchingSafe {
        ensureOpen()
        val relPath = toRelativePath(path)
        if (relPath.isEmpty()) {
            throw IllegalArgumentException("Root share tidak dapat dihapus")
        }
        withSession { session ->
            SmbDeletePlanner.delete(session, relPath, recursive)
        }
    }

    override suspend fun rename(oldPath: String, newPath: String): Result<Unit> = runCatchingSafe {
        ensureOpen()
        val oldRel = toRelativePath(oldPath)
        val newRel = toRelativePath(newPath)
        if (oldRel.isEmpty() || newRel.isEmpty()) {
            throw IllegalArgumentException("Path tidak valid")
        }
        withSession { session ->
            session.rename(oldRel, newRel)
        }
    }

    override suspend fun exists(path: String): Boolean {
        if (closed.get()) return false
        val relPath = toRelativePath(path)
        if (relPath.isEmpty()) return true
        return try {
            withSession { session ->
                session.exists(relPath)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
    }

    override suspend fun existsStrict(path: String): Boolean {
        if (closed.get()) throw java.io.IOException("Koneksi SMB sudah ditutup")
        val relPath = toRelativePath(path)
        if (relPath.isEmpty()) return true
        return withSession { session -> session.exists(relPath) }
    }

    override fun toString(): String =
        "SmbVfsProvider(providerId=$providerId, uri=${config.displayUri()})"

    private suspend fun <T> withSession(block: (SmbShareSession) -> T): T = withContext(ioDispatcher) {
        ensureOpen()
        val (session, justReconnected) = acquireSession()
        try {
            block(session)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (!justReconnected && !closed.get() && isConnectionDrop(e, session)) {
                val freshSession = reconnectIfStillSame(session)
                block(freshSession)
            } else {
                throw e
            }
        }
    }

    private suspend fun acquireSession(): Pair<SmbShareSession, Boolean> {
        ensureOpen()
        val existing = currentSession
        if (existing != null && runCatching { existing.isConnected }.getOrDefault(false)) {
            return existing to false
        }
        return sessionMutex.withLock {
            ensureOpen()
            val locked = currentSession
            if (locked != null && runCatching { locked.isConnected }.getOrDefault(false)) {
                locked to false
            } else {
                connectLocked() to true
            }
        }
    }

    private suspend fun reconnectIfStillSame(failedSession: SmbShareSession): SmbShareSession {
        ensureOpen()
        return sessionMutex.withLock {
            ensureOpen()
            val locked = currentSession
            if (locked != null &&
                locked !== failedSession &&
                runCatching { locked.isConnected }.getOrDefault(false)
            ) {
                locked
            } else {
                connectLocked()
            }
        }
    }

    private fun connectLocked(): SmbShareSession {
        ensureOpen()
        validateConfig()
        val old = currentSession
        currentSession = null
        if (old != null) {
            runCatching { old.close() }
        }
        val newSession = try {
            connector.connect(config, secret)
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
            runCatching { newSession.close() }
            throw IOException(CLOSED_MESSAGE)
        }
        currentSession = newSession
        return newSession
    }

    private fun ensureOpen() {
        if (closed.get()) {
            throw IOException(CLOSED_MESSAGE)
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
        if (config.shareName.isNullOrBlank()) {
            throw VfsConnectionException(
                ConnectionErrorKind.CONFIG_INVALID,
                "Nama share belum diisi"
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

    internal fun isConnectionDrop(e: Throwable, session: SmbShareSession): Boolean {
        if (e is FileNotFoundException || e is FileAlreadyExistsException) return false
        if (e is SocketException || e is EOFException || e is SocketTimeoutException) return true
        if (e is IOException && !runCatching { session.isConnected }.getOrDefault(false)) return true
        return false
    }

    private fun toRelativePath(rawPath: String): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return ""
        val rawSegments = trimmed.split(PATH_SEPARATOR_REGEX)
        if (rawSegments.any { it == ".." }) {
            throw IllegalArgumentException("Path tidak valid")
        }
        val segments = rawSegments.filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty()) return ""
        return segments.joinToString("/")
    }

    private fun joinProviderPath(parentRelative: String, childName: String): String {
        return if (parentRelative.isEmpty()) {
            "/$childName"
        } else {
            "/$parentRelative/$childName"
        }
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
