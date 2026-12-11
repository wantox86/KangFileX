package com.wantox86.kangfilex.data.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.commons.EnumWithValue
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskEntry
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import com.wantox86.kangfilex.data.net.HostNames
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.FileAlreadyExistsException
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

class SmbjSessionConnector : SmbSessionConnector {

    override fun connect(config: ServerConfig, secret: String?): SmbShareSession {
        val rawHost = config.host.trim()
        if (rawHost.isEmpty()) {
            throw VfsConnectionException(
                ConnectionErrorKind.CONFIG_INVALID,
                "Host server belum diisi"
            )
        }
        val host = HostNames.toAscii(rawHost)
            ?: throw VfsConnectionException(
                ConnectionErrorKind.CONFIG_INVALID,
                "Host server tidak valid"
            )
        val shareName = config.shareName?.trim()?.trim('/', '\\').orEmpty()
        if (shareName.isEmpty()) {
            throw VfsConnectionException(
                ConnectionErrorKind.CONFIG_INVALID,
                "Nama share belum diisi"
            )
        }
        val port = if (config.port > 0) config.port else ProtocolType.SMB.defaultPort

        val smbConfig = SmbConfig.builder()
            .withTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .withSoTimeout(SO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .withMultiProtocolNegotiate(true)
            .build()

        val client = SMBClient(smbConfig)
        var connection: Connection? = null
        var session: Session? = null
        var share: DiskShare? = null
        var stage = SmbConnectStage.CONNECT

        try {
            val activeConnection = client.connect(host, port)
            connection = activeConnection
            stage = SmbConnectStage.AUTHENTICATE
            val attempts = smbAuthAttempts(config, secret)
            val activeSession = authenticateWithFallback(attempts) { ctx ->
                activeConnection.authenticate(ctx)
            }
            session = activeSession
            stage = SmbConnectStage.CONNECT_SHARE
            val rawShare = activeSession.connectShare(shareName)
            val diskShare = rawShare as? DiskShare
                ?: run {
                    runCatching { rawShare.close() }
                    throw VfsConnectionException(
                        ConnectionErrorKind.SHARE_NOT_FOUND,
                        "Share bukan folder penyimpanan"
                    )
                }
            share = diskShare
            return SmbjShareSession(
                client = client,
                connection = activeConnection,
                session = activeSession,
                share = diskShare
            )
        } catch (e: Throwable) {
            runCatching { share?.close() }
            runCatching { session?.close() }
            runCatching { connection?.close() }
            runCatching { client.close() }
            if (e is VfsConnectionException) throw e
            throw mapSmbConnectFailure(e, stage, anonymousMode = config.anonymous)
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_SECONDS = 20L
        const val SO_TIMEOUT_SECONDS = 30L
    }
}

internal enum class SmbConnectStage {
    CONNECT,
    AUTHENTICATE,
    CONNECT_SHARE
}

private const val MAX_CAUSE_DEPTH = 16
private const val ANONYMOUS_REJECTED_MESSAGE =
    "Server menolak akses tanpa login (anonymous/guest), coba isi username dan password"

/**
 * Menyusun urutan konteks autentikasi SMB yang akan dicoba.
 * - Mode anonymous: coba guest() terlebih dahulu lalu anonymous() sebagai fallback terakhir
 *   (pada smbj 0.13.0 + Samba SMB3, anonymous() tidak memiliki session key sehingga memicu NPE).
 * - Non-anonymous dengan username kosong: gunakan guest() (perilaku lama).
 * - Non-anonymous dengan username terisi: hanya satu konteks berpassword tanpa fallback guest.
 */
internal fun smbAuthAttempts(
    config: ServerConfig,
    secret: String?
): List<AuthenticationContext> {
    if (config.anonymous) {
        return listOf(
            AuthenticationContext.guest(),
            AuthenticationContext.anonymous()
        )
    }
    val username = config.username?.trim().orEmpty()
    if (username.isEmpty()) {
        return listOf(AuthenticationContext.guest())
    }
    return listOf(
        AuthenticationContext(
            username,
            secret.orEmpty().toCharArray(),
            config.domain?.trim().orEmpty()
        )
    )
}

/**
 * Mencoba autentikasi SMB secara berurutan dengan fallback hanya untuk kegagalan autentikasi
 * yang layak dicoba ulang (status auth SMB atau NPE/IllegalStateException dari sesi anonim smbj).
 * Kegagalan transport/jaringan/timeout langsung dilempar tanpa mencoba konteks berikutnya.
 */
internal fun <T> authenticateWithFallback(
    attempts: List<AuthenticationContext>,
    authenticate: (AuthenticationContext) -> T
): T {
    require(attempts.isNotEmpty()) { "Daftar percobaan autentikasi SMB tidak boleh kosong" }
    val previousErrors = mutableListOf<Throwable>()
    for ((index, attempt) in attempts.withIndex()) {
        try {
            return authenticate(attempt)
        } catch (t: Throwable) {
            val hasNext = index < attempts.lastIndex
            if (hasNext && isRetryableAuthFailure(t)) {
                previousErrors.add(t)
                continue
            }
            for (prev in previousErrors) {
                if (prev !== t) {
                    t.addSuppressed(prev)
                }
            }
            throw t
        }
    }
    error("Tidak mungkin tercapai: daftar percobaan autentikasi kosong")
}

/**
 * Memetakan kegagalan koneksi SMB menjadi [VfsConnectionException] dengan pesan bahasa Indonesia
 * yang jelas dan bebas secret/kredensial.
 */
internal fun mapSmbConnectFailure(
    error: Throwable,
    stage: SmbConnectStage,
    anonymousMode: Boolean
): VfsConnectionException {
    val causes = collectCauses(error)

    if (causes.any { isTimeoutCause(it) }) {
        return VfsConnectionException(
            kind = ConnectionErrorKind.TIMEOUT,
            message = VfsConnectionException.defaultMessage(ConnectionErrorKind.TIMEOUT),
            cause = error
        )
    }

    val smbApiException = causes.filterIsInstance<SMBApiException>().firstOrNull()
    if (smbApiException != null) {
        val statusName = smbApiException.status?.name.orEmpty()
        return when {
            stage == SmbConnectStage.AUTHENTICATE && isAuthFailureStatus(statusName) -> {
                val message = if (anonymousMode) {
                    ANONYMOUS_REJECTED_MESSAGE
                } else {
                    "Login gagal, cek username dan password"
                }
                VfsConnectionException(
                    kind = ConnectionErrorKind.AUTH_FAILED,
                    message = message,
                    cause = error
                )
            }
            stage == SmbConnectStage.CONNECT_SHARE && statusName == "STATUS_BAD_NETWORK_NAME" -> {
                VfsConnectionException(
                    kind = ConnectionErrorKind.SHARE_NOT_FOUND,
                    message = VfsConnectionException.defaultMessage(ConnectionErrorKind.SHARE_NOT_FOUND),
                    cause = error
                )
            }
            stage == SmbConnectStage.CONNECT_SHARE && statusName == "STATUS_ACCESS_DENIED" -> {
                VfsConnectionException(
                    kind = ConnectionErrorKind.AUTH_FAILED,
                    message = "Akses ke share ditolak, cek izin user atau guest di server",
                    cause = error
                )
            }
            else -> {
                val displayStatus = statusName.ifEmpty { "UNKNOWN" }
                VfsConnectionException(
                    kind = ConnectionErrorKind.UNKNOWN,
                    message = "Server SMB menolak permintaan ($displayStatus)",
                    cause = error
                )
            }
        }
    }

    if (stage == SmbConnectStage.AUTHENTICATE &&
        anonymousMode &&
        causes.any { it is NullPointerException || it is IllegalStateException }
    ) {
        return VfsConnectionException(
            kind = ConnectionErrorKind.AUTH_FAILED,
            message = ANONYMOUS_REJECTED_MESSAGE,
            cause = error
        )
    }

    if (causes.any { isUnreachableCause(it) }) {
        return VfsConnectionException(
            kind = ConnectionErrorKind.UNREACHABLE,
            message = VfsConnectionException.defaultMessage(ConnectionErrorKind.UNREACHABLE),
            cause = error
        )
    }

    return VfsConnectionException(
        kind = ConnectionErrorKind.UNKNOWN,
        message = VfsConnectionException.defaultMessage(ConnectionErrorKind.UNKNOWN),
        cause = error
    )
}

private fun isRetryableAuthFailure(error: Throwable): Boolean {
    val causes = collectCauses(error)
    if (causes.any {
            isTimeoutCause(it) ||
                isUnreachableCause(it) ||
                it is TransportException
        }
    ) {
        return false
    }
    val smbApiException = causes.filterIsInstance<SMBApiException>().firstOrNull()
    if (smbApiException != null) {
        return isAuthFailureStatus(smbApiException.status?.name.orEmpty())
    }
    return causes.any { it is NullPointerException || it is IllegalStateException }
}

private fun collectCauses(root: Throwable): List<Throwable> {
    val result = ArrayList<Throwable>(4)
    var current: Throwable? = root
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH && !result.contains(current)) {
        result.add(current)
        current = current.cause
        depth++
    }
    return result
}

private fun isTimeoutCause(t: Throwable): Boolean {
    if (t is SocketTimeoutException || t is TimeoutException) return true
    // Jangan membandingkan nama kelas: R8 me-rename kelas pustaka (smbj) di build release.
    if (t is TransportException) {
        val msg = t.message.orEmpty()
        if (msg.contains("timeout", ignoreCase = true) || msg.contains("timed out", ignoreCase = true)) {
            return true
        }
    }
    return false
}

private fun isUnreachableCause(t: Throwable): Boolean {
    return t is ConnectException ||
        t is UnknownHostException ||
        t is NoRouteToHostException ||
        t is SocketException
}

private fun isAuthFailureStatus(statusName: String): Boolean {
    if (statusName.isEmpty()) return false
    return statusName == "STATUS_LOGON_FAILURE" ||
        statusName == "STATUS_ACCESS_DENIED" ||
        statusName == "STATUS_WRONG_PASSWORD" ||
        statusName == "STATUS_NO_SUCH_USER" ||
        statusName == "STATUS_ACCOUNT_RESTRICTION" ||
        statusName == "STATUS_ACCOUNT_DISABLED" ||
        statusName == "STATUS_ACCOUNT_LOCKED_OUT" ||
        statusName.startsWith("STATUS_ACCOUNT_") ||
        statusName.contains("LOGON", ignoreCase = true) ||
        statusName.contains("PASSWORD", ignoreCase = true)
}

class SmbjShareSession(
    private val client: SMBClient,
    private val connection: Connection,
    private val session: Session,
    private val share: DiskShare
) : SmbShareSession {

    private val closed = AtomicBoolean(false)

    override val isConnected: Boolean
        get() = !closed.get() && runCatching { connection.isConnected && share.isConnected }.getOrDefault(false)

    override fun list(path: String): List<SmbEntry> {
        val smbPath = toSmbPath(path)
        val rawList: List<FileIdBothDirectoryInformation> = try {
            share.list(smbPath)
        } catch (e: SMBApiException) {
            throw mapSmbFileException(e, path)
        }
        return rawList.mapNotNull { info ->
            val name = info.fileName ?: return@mapNotNull null
            if (name == "." || name == "..") return@mapNotNull null
            val isDir = EnumWithValue.EnumUtils.isSet(
                info.fileAttributes,
                FileAttributes.FILE_ATTRIBUTE_DIRECTORY
            )
            val lastModified = info.lastWriteTime?.toEpochMillis() ?: 0L
            // Reparse point: untuk entri ini field EaSize berisi reparse tag (MS-FSCC 2.4.17). Hanya tag
            // SYMLINK/MOUNT_POINT yang dianggap symlink; reparse lain (dedup, cloud files) tetap file biasa.
            val isReparse = EnumWithValue.EnumUtils.isSet(
                info.fileAttributes,
                FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT
            )
            val isLink = isReparse && isLinkReparseTag(info.eaSize)
            SmbEntry(
                name = name,
                isDirectory = isDir,
                size = if (isDir) 0L else info.endOfFile,
                lastModified = lastModified,
                isSymlink = isLink,
                fileId = info.fileId
            )
        }
    }

    override fun openRead(path: String): InputStream {
        val smbPath = toSmbPath(path)
        val file: SmbFile = try {
            share.openFile(
                smbPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null
            )
        } catch (e: SMBApiException) {
            throw mapSmbFileException(e, path)
        }
        return try {
            val rawStream = file.inputStream
            HandleClosingInputStream(rawStream, file)
        } catch (t: Throwable) {
            runCatching { file.close() }
            throw t
        }
    }

    override fun openWrite(path: String, overwrite: Boolean): OutputStream {
        val smbPath = toSmbPath(path)
        val disposition = if (overwrite) {
            SMB2CreateDisposition.FILE_OVERWRITE_IF
        } else {
            SMB2CreateDisposition.FILE_CREATE
        }
        val file: SmbFile = try {
            share.openFile(
                smbPath,
                EnumSet.of(AccessMask.GENERIC_WRITE),
                EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                SMB2ShareAccess.ALL,
                disposition,
                EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
            )
        } catch (e: SMBApiException) {
            if (!overwrite && isNameCollision(e)) {
                throw FileAlreadyExistsException(path)
            }
            throw mapSmbFileException(e, path)
        }
        return try {
            val rawStream = file.getOutputStream(false)
            HandleClosingOutputStream(rawStream, file)
        } catch (t: Throwable) {
            runCatching { file.close() }
            throw t
        }
    }

    override fun mkdir(path: String) {
        val smbPath = toSmbPath(path)
        try {
            share.mkdir(smbPath)
        } catch (e: SMBApiException) {
            if (isNameCollision(e)) {
                throw FileAlreadyExistsException(path)
            }
            throw mapSmbFileException(e, path)
        }
    }

    /**
     * Primitif hapus: file via `rm`, folder via `rmdir(recursive = false)`. Entri symlink/junction TIDAK ditangani
     * di sini (lihat [SmbDeletePlanner], dipanggil dari `SmbVfsProvider.delete`). `recursive = true` memakai
     * perencana yang sama (tak pernah menelusuri link).
     */
    override fun delete(path: String, recursive: Boolean) {
        if (recursive) {
            try {
                SmbDeletePlanner.delete(this, path, recursive = true)
            } catch (e: SMBApiException) {
                throw mapSmbFileException(e, path)
            }
            return
        }
        val smbPath = toSmbPath(path)
        try {
            when {
                share.folderExists(smbPath) -> share.rmdir(smbPath, false)
                share.fileExists(smbPath) -> share.rm(smbPath)
                else -> throw FileNotFoundException("File atau folder tidak ditemukan: /$path")
            }
        } catch (e: SMBApiException) {
            throw mapSmbFileException(e, path)
        }
    }

    override fun deleteFile(path: String) {
        try {
            share.rm(toSmbPath(path))
        } catch (e: SMBApiException) {
            throw mapSmbFileException(e, path)
        }
    }

    override fun deleteDir(path: String) {
        try {
            share.rmdir(toSmbPath(path), false)
        } catch (e: SMBApiException) {
            throw mapSmbFileException(e, path)
        }
    }

    /**
     * Hapus link file tanpa mengikuti target: `DiskShare.rm` smbj 0.13.0 membuka TANPA `FILE_OPEN_REPARSE_POINT`
     * (mengikuti link), jadi di sini dibuka sendiri dengan `FILE_OPEN_REPARSE_POINT` + `DELETE_ON_CLOSE`
     * (semantik NTFS: yang dihapus reparse point-nya sendiri). Belum diuji terhadap server Windows asli.
     */
    override fun deleteLink(path: String) {
        val smbPath = toSmbPath(path)
        try {
            val entry = share.open(
                smbPath,
                EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES),
                EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_DELETE, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_READ),
                SMB2CreateDisposition.FILE_OPEN,
                EnumSet.of(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)
            )
            try {
                entry.deleteOnClose()
            } finally {
                runCatching { entry.close() }
            }
        } catch (e: SMBApiException) {
            throw mapSmbFileException(e, path)
        }
    }

    override fun rename(oldPath: String, newPath: String) {
        val oldSmbPath = toSmbPath(oldPath)
        val newSmbPath = toSmbPath(newPath)
        val (isDir, exists) = try {
            val dir = share.folderExists(oldSmbPath)
            dir to (dir || share.fileExists(oldSmbPath))
        } catch (e: SMBApiException) {
            throw mapSmbFileException(e, oldPath)
        }
        if (!exists) {
            throw FileNotFoundException("Sumber tidak ditemukan: /$oldPath")
        }
        val accessMask = EnumSet.of(
            AccessMask.DELETE,
            AccessMask.FILE_READ_ATTRIBUTES,
            AccessMask.SYNCHRONIZE
        )
        val entry: DiskEntry = try {
            if (isDir) {
                share.openDirectory(
                    oldSmbPath,
                    accessMask,
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                )
            } else {
                share.openFile(
                    oldSmbPath,
                    accessMask,
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                )
            }
        } catch (e: SMBApiException) {
            throw mapSmbFileException(e, oldPath)
        }
        try {
            entry.rename(newSmbPath, false)
        } catch (e: SMBApiException) {
            if (isNameCollision(e)) {
                throw FileAlreadyExistsException(newPath)
            }
            throw mapSmbFileException(e, oldPath)
        } finally {
            runCatching { entry.close() }
        }
    }

    override fun exists(path: String): Boolean {
        val smbPath = toSmbPath(path)
        if (smbPath.isEmpty()) return true
        return try {
            share.fileExists(smbPath) || share.folderExists(smbPath)
        } catch (e: SMBApiException) {
            throw mapSmbFileException(e, path)
        }
    }

    override fun isDirectory(path: String): Boolean {
        val smbPath = toSmbPath(path)
        if (smbPath.isEmpty()) return true
        return try {
            share.folderExists(smbPath)
        } catch (e: SMBApiException) {
            throw mapSmbFileException(e, path)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { share.close() }
        runCatching { session.close() }
        runCatching { connection.close() }
        runCatching { client.close() }
    }

    private fun toSmbPath(path: String): String =
        path.trim('/').replace('/', '\\')

    private fun isNameCollision(e: SMBApiException): Boolean =
        e.status?.name == "STATUS_OBJECT_NAME_COLLISION"

    private fun mapSmbFileException(e: SMBApiException, path: String): IOException {
        return when (e.status?.name) {
            "STATUS_OBJECT_NAME_NOT_FOUND",
            "STATUS_OBJECT_PATH_NOT_FOUND",
            "STATUS_NO_SUCH_FILE" -> FileNotFoundException("Tidak ditemukan: /$path")

            "STATUS_OBJECT_NAME_COLLISION" -> FileAlreadyExistsException(path)
            "STATUS_ACCESS_DENIED" -> IOException("Akses ditolak: /$path", e)
            "STATUS_DIRECTORY_NOT_EMPTY" -> IOException("Folder tidak kosong: /$path", e)
            else -> IOException("Operasi SMB gagal (${e.status?.name ?: "UNKNOWN"})", e)
        }
    }

    private class HandleClosingInputStream(
        delegate: InputStream,
        private val handle: SmbFile
    ) : FilterInputStream(delegate) {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            var firstError: Throwable? = null
            try {
                super.close()
            } catch (t: Throwable) {
                firstError = t
            }
            try {
                handle.close()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
            if (firstError != null) {
                if (firstError is IOException) throw firstError
                throw IOException("Gagal menutup stream baca SMB", firstError)
            }
        }
    }

    private class HandleClosingOutputStream(
        delegate: OutputStream,
        private val handle: SmbFile
    ) : FilterOutputStream(delegate) {
        private val closed = AtomicBoolean(false)

        override fun write(b: ByteArray) {
            out.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            var firstError: Throwable? = null
            try {
                out.flush()
            } catch (t: Throwable) {
                firstError = t
            }
            try {
                out.close()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
            try {
                handle.close()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
            if (firstError != null) {
                if (firstError is IOException) throw firstError
                throw IOException("Gagal menutup stream tulis SMB", firstError)
            }
        }
    }
}

private const val IO_REPARSE_TAG_MOUNT_POINT = 0xA0000003L
private const val IO_REPARSE_TAG_SYMLINK = 0xA000000CL
private const val IO_REPARSE_TAG_LX_SYMLINK = 0xA000001DL

/**
 * `true` bila reparse tag (dari EaSize entri listing) adalah symlink, junction (mount point), atau symlink WSL
 * (`LX_SYMLINK`). Hanya bermakna pada server Windows; Samba/Linux menyelesaikan symlink di sisi server dan tak
 * pernah melaporkan reparse tag ke klien.
 */
internal fun isLinkReparseTag(tag: Long): Boolean {
    val t = tag and 0xFFFFFFFFL
    return t == IO_REPARSE_TAG_SYMLINK || t == IO_REPARSE_TAG_MOUNT_POINT || t == IO_REPARSE_TAG_LX_SYMLINK
}
