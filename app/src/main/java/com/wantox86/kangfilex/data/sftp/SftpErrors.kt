package com.wantox86.kangfilex.data.sftp

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.SftpException
import com.wantox86.kangfilex.data.ssh.HostKeyFailure
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.FileAlreadyExistsException

/** Pemetaan galat JSch ke pola galat aplikasi (pesan aman: tanpa secret/host key/isi key). */
object SftpErrors {

    const val PRIVATE_KEY_INVALID_MESSAGE = "Private key tidak valid atau formatnya tidak didukung"
    const val PASSPHRASE_REQUIRED_MESSAGE = "Private key butuh passphrase"
    const val PASSPHRASE_WRONG_MESSAGE = "Passphrase salah"
    const val AUTH_FAILED_KEY_MESSAGE = "Autentikasi gagal, key ditolak server atau username salah"
    const val AUTH_FAILED_PASSWORD_MESSAGE = "Autentikasi gagal, cek username dan password"
    const val ALGORITHM_MESSAGE =
        "Server dan aplikasi tidak punya algoritma SSH yang cocok (server mungkin terlalu lama atau hanya menawarkan algoritma yang dinonaktifkan karena tidak aman)"
    const val KEY_ALGORITHM_UNSUPPORTED_MESSAGE =
        "Tipe key ini belum didukung di perangkat ini; gunakan key RSA (2048+ bit) atau ECDSA"
    const val HOST_TRUSTED_RETRY_MESSAGE =
        "Koneksi terputus setelah host dipercaya (server menutup sesi yang menunggu terlalu lama). Host sudah tersimpan; bila koneksi terputus lagi, coba hubungkan lagi"
    const val CONNECTION_LOST_MESSAGE = "Koneksi SFTP terputus"

    fun mapConnectFailure(
        error: Throwable,
        hostKeyFailure: HostKeyFailure?,
        usedKeyAuth: Boolean,
        hostJustTrusted: Boolean = false
    ): VfsConnectionException {
        if (error is VfsConnectionException) return error
        when (hostKeyFailure) {
            HostKeyFailure.REJECTED_NEW -> return conn(ConnectionErrorKind.HOST_KEY_REJECTED, error)
            HostKeyFailure.REJECTED_CHANGED -> return conn(ConnectionErrorKind.HOST_KEY_CHANGED, error)
            HostKeyFailure.UNVERIFIED -> return conn(ConnectionErrorKind.HOST_KEY_UNVERIFIED, error)
            HostKeyFailure.WEAK_KEY -> return VfsConnectionException(
                ConnectionErrorKind.HOST_KEY_REJECTED,
                "Host key server memakai algoritma/ukuran yang tidak aman (mis. DSA atau RSA < 2048 bit), koneksi dibatalkan",
                error
            )
            null -> Unit
        }
        val causes = causeChain(error)
        val messages = causes.mapNotNull { it.message }.joinToString(" | ").lowercase()
        val kind = when {
            causes.any { it is UnknownHostException || it is ConnectException || it is NoRouteToHostException } ->
                ConnectionErrorKind.UNREACHABLE
            causes.any { it is SocketTimeoutException } || messages.contains("timeout") ->
                ConnectionErrorKind.TIMEOUT
            messages.contains("auth fail") || messages.contains("auth cancel") || messages.contains("userauth fail") ->
                ConnectionErrorKind.AUTH_FAILED
            messages.contains("algorithm negotiation fail") -> ConnectionErrorKind.CONFIG_INVALID
            else -> ConnectionErrorKind.UNKNOWN
        }
        // Hanya untuk pola putus-oleh-server (jsch: "Connection closed", EOF, reset); timeout jaringan sungguhan tetap pesan biasa.
        if (hostJustTrusted && (kind == ConnectionErrorKind.UNKNOWN || kind == ConnectionErrorKind.TIMEOUT) &&
            looksLikeServerClosed(messages, causes)) {
            return VfsConnectionException(kind, HOST_TRUSTED_RETRY_MESSAGE, error)
        }
        val message = when {
            kind == ConnectionErrorKind.AUTH_FAILED ->
                if (usedKeyAuth) AUTH_FAILED_KEY_MESSAGE else AUTH_FAILED_PASSWORD_MESSAGE
            kind == ConnectionErrorKind.CONFIG_INVALID -> ALGORITHM_MESSAGE
            else -> VfsConnectionException.defaultMessage(kind)
        }
        return VfsConnectionException(kind, message, error)
    }

    private fun conn(kind: ConnectionErrorKind, cause: Throwable) =
        VfsConnectionException(kind, VfsConnectionException.defaultMessage(kind), cause)

    /** Memetakan [SftpException] / [JSchException] saat operasi file ke IOException standar aplikasi. */
    fun mapOperation(error: Throwable, path: String): IOException {
        if (error is IOException) return error
        if (error is SftpException) {
            val connectionLost = error.id == ChannelSftp.SSH_FX_NO_CONNECTION ||
                error.id == ChannelSftp.SSH_FX_CONNECTION_LOST ||
                causeChain(error).any { it is IOException || it is JSchException } ||
                looksLikeConnectionDrop(error.message)
            if (connectionLost) return SocketException(CONNECTION_LOST_MESSAGE).also { it.initCause(error) }
            val raw = error.message.orEmpty().lowercase()
            return when (error.id) {
                ChannelSftp.SSH_FX_NO_SUCH_FILE ->
                    FileNotFoundException("File atau folder tidak ditemukan: $path")
                ChannelSftp.SSH_FX_PERMISSION_DENIED ->
                    IOException("$path: EACCES (Permission denied)", error)
                else -> when {
                    raw.contains("no space") || raw.contains("quota") ->
                        IOException("$path: ENOSPC (No space left on device)", error)
                    raw.contains("exist") -> FileAlreadyExistsException(path)
                    raw.contains("not empty") -> IOException("Folder tidak kosong: $path", error)
                    else -> IOException("Operasi SFTP gagal", error)
                }
            }
        }
        if (error is JSchException) {
            return SocketException(CONNECTION_LOST_MESSAGE).also { it.initCause(error) }
        }
        return IOException("Operasi SFTP gagal", error)
    }

    fun isConnectionDrop(e: Throwable): Boolean {
        if (e is FileNotFoundException || e is FileAlreadyExistsException) return false
        return e is SocketException || e is java.io.EOFException || e is SocketTimeoutException ||
            causeChain(e).any { it is JSchException }
    }

    private fun looksLikeServerClosed(messages: String, causes: List<Throwable>): Boolean =
        causes.any { it is java.io.EOFException } ||
            messages.contains("connection closed") || messages.contains("end of io stream") ||
            messages.contains("connection reset") || messages.contains("broken pipe") ||
            messages.contains("socket is closed") || messages.contains("eof")

    private fun looksLikeConnectionDrop(message: String?): Boolean {
        val m = message?.lowercase() ?: return false
        return m.contains("pipe closed") || m.contains("session is down") ||
            m.contains("channel is not opened") || m.contains("connection reset") || m.contains("broken pipe")
    }

    fun causeChain(root: Throwable): List<Throwable> {
        val out = ArrayList<Throwable>(6)
        var cur: Throwable? = root
        while (cur != null && out.size < 8 && out.none { it === cur }) {
            out.add(cur)
            cur = cur.cause
        }
        return out
    }
}
