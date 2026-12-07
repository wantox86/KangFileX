package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.UploadUnverifiedException
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import java.io.EOFException
import java.io.FileNotFoundException
import java.net.SocketException
import java.net.SocketTimeoutException

object TransferFailureMessages {

    private const val MAX_CAUSE_DEPTH = 8
    private const val ELLIPSIS = "\u2026"
    private const val MANUAL_CHECK_HINT = "Periksa server secara manual"
    private const val DEFAULT_UPLOAD_UNVERIFIED =
        "Upload tidak dapat diverifikasi: berkas tidak ditemukan di server setelah diunggah. Periksa server secara manual."
    private const val SERVER_DISCONNECTED = "Server terputus; transfer dibatalkan"
    private const val FILE_NOT_FOUND_PREFIX = "Berkas tidak ditemukan"
    private const val DEFAULT_IO_ERROR = "kesalahan I/O"

    private val CONTROL_CHARS_REGEX = Regex("""[\u0000-\u001F\u007F-\u009F]""")
    private val URL_CREDENTIALS_REGEX = Regex("""([a-zA-Z][a-zA-Z0-9+.-]*://)([^/\s]+)@""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    fun describe(error: Throwable): String {
        val chain = collectCauseChain(error)

        val unverified = chain.firstOrNull { it is UploadUnverifiedException } as? UploadUnverifiedException
        if (unverified != null) {
            val raw = sanitize(unverified.message.orEmpty())
            return when {
                raw.isEmpty() -> DEFAULT_UPLOAD_UNVERIFIED
                raw.contains(MANUAL_CHECK_HINT, ignoreCase = true) -> raw
                else -> "$raw $MANUAL_CHECK_HINT."
            }
        }

        val connectionError = chain.firstOrNull { it is VfsConnectionException } as? VfsConnectionException
        if (connectionError != null) {
            return when (connectionError.kind) {
                ConnectionErrorKind.TIMEOUT,
                ConnectionErrorKind.UNREACHABLE -> SERVER_DISCONNECTED
                else -> sanitize(connectionError.message.orEmpty()).ifEmpty {
                    VfsConnectionException.defaultMessage(connectionError.kind)
                }
            }
        }

        if (chain.any(::isNetworkDisconnect)) {
            return SERVER_DISCONNECTED
        }

        val notFound = chain.firstOrNull { it is FileNotFoundException }
        if (notFound != null) {
            val message = sanitize(notFound.message.orEmpty())
            return if (message.isNotEmpty()) {
                "$FILE_NOT_FOUND_PREFIX: $message"
            } else {
                FILE_NOT_FOUND_PREFIX
            }
        }

        return sanitize(error.message.orEmpty()).ifEmpty { DEFAULT_IO_ERROR }
    }

    fun sanitize(text: String): String {
        if (text.isEmpty()) return ""
        val withoutControls = CONTROL_CHARS_REGEX.replace(text, " ")
        val withoutCredentials = URL_CREDENTIALS_REGEX.replace(withoutControls, "$1***@")
        return MULTI_SPACE_REGEX.replace(withoutCredentials, " ").trim()
    }

    fun truncate(text: String, max: Int): String {
        if (max < 2) return ELLIPSIS
        if (text.length <= max) return text
        return text.substring(0, max - 1) + ELLIPSIS
    }

    private fun collectCauseChain(root: Throwable): List<Throwable> {
        val chain = ArrayList<Throwable>(MAX_CAUSE_DEPTH)
        var current: Throwable? = root
        while (current != null && chain.size < MAX_CAUSE_DEPTH) {
            if (chain.any { it === current }) break
            chain.add(current)
            current = current.cause
        }
        return chain
    }

    private fun isNetworkDisconnect(error: Throwable): Boolean {
        if (error is SocketException || error is SocketTimeoutException || error is EOFException) {
            return true
        }
        val simpleName = error.javaClass.simpleName.orEmpty()
        return simpleName.contains("ConnectionClosed")
    }
}
