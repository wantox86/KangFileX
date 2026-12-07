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
    private val BIDI_FORMAT_CHARS_REGEX =
        Regex("""[\u202A-\u202E\u200E\u200F\u2066-\u2069\u061C\u200B\u2060\uFEFF]""")
    private val URL_CREDENTIALS_REGEX = Regex("""([a-zA-Z][a-zA-Z0-9+.-]*://)\S*@""")
    private val BARE_CREDENTIALS_REGEX = Regex("""\b[\w.\-]+:[^\s@/]+@""")
    private val AUTHORIZATION_REGEX = Regex(
        """\bauthorization\b\s*[:=]\s*(?:(?:bearer|basic|digest|negotiate|token)\s+)?\S+""",
        RegexOption.IGNORE_CASE
    )
    private val SECRET_PAIR_REGEX = Regex(
        """\b(password|passwd|pass|pwd|token|secret|api[-_]?key)\b\s*[=:]\s*\S+""",
        RegexOption.IGNORE_CASE
    )
    private val AUTH_USER_REGEX = Regex(
        """\b((?:authentication|login|auth|access)\s+(?:failed|denied)\s+for(?:\s+user)?|for\s+user)\s+(?:'[^']*'|"[^"]*"|[^\s'"]+)""",
        RegexOption.IGNORE_CASE
    )
    private val FTP_USER_REGEX = Regex("""\bUSER\s+\S+""")
    private val TRAILING_PAREN_REGEX = Regex("""\s*\([^()]*\)\s*$""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")
    private val DANGLING_TAIL_CHARS = setOf('\u200D', '\uFE0E', '\uFE0F')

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
            val raw = notFound.message.orEmpty()
            val lower = raw.lowercase()
            val withoutSuffix = TRAILING_PAREN_REGEX.replace(raw, "")
            val nameStart = maxOf(withoutSuffix.lastIndexOf('/'), withoutSuffix.lastIndexOf('\\')) + 1
            val name = sanitize(withoutSuffix.substring(nameStart))
            return when {
                lower.contains("permission denied") || lower.contains("eacces") ->
                    if (name.isNotEmpty()) "Izin akses ditolak: $name" else "Izin akses ditolak"
                lower.contains("no space left") || lower.contains("enospc") ->
                    "Ruang penyimpanan penuh"
                lower.contains("read-only file system") || lower.contains("erofs") ->
                    "Penyimpanan hanya-baca"
                name.isNotEmpty() -> "$FILE_NOT_FOUND_PREFIX: $name"
                else -> FILE_NOT_FOUND_PREFIX
            }
        }

        return sanitize(error.message.orEmpty()).ifEmpty { DEFAULT_IO_ERROR }
    }

    /**
     * Membersihkan pesan mentah sebelum ditampilkan: karakter kontrol diganti spasi, karakter
     * format/bidi berbahaya dihapus (ZWJ/ZWNJ dipertahankan), lalu kredensial disamarkan.
     *
     * Batasan yang diterima: URL berskema yang path-nya memuat '@' setelah host ikut terpotong
     * (sisi aman). Nama pengguna dengan frasa selain pola yang dikenal tidak tersaring, dan
     * path lengkap pada pesan umum tidak disaring.
     */
    fun sanitize(text: String): String {
        if (text.isEmpty()) return ""
        var result = CONTROL_CHARS_REGEX.replace(text, " ")
        result = BIDI_FORMAT_CHARS_REGEX.replace(result, "")
        result = URL_CREDENTIALS_REGEX.replace(result, "$1***@")
        result = BARE_CREDENTIALS_REGEX.replace(result, "***@")
        result = AUTHORIZATION_REGEX.replace(result, "Authorization=***")
        result = SECRET_PAIR_REGEX.replace(result, "$1=***")
        result = AUTH_USER_REGEX.replace(result, "$1 ***")
        result = FTP_USER_REGEX.replace(result, "USER ***")
        return MULTI_SPACE_REGEX.replace(result, " ").trim()
    }

    fun truncate(text: String, max: Int): String {
        if (max < 2) return ELLIPSIS
        if (text.length <= max) return text
        var end = max - 1
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end -= 1
        while (end > 0 && text[end - 1] in DANGLING_TAIL_CHARS) end -= 1
        return text.substring(0, end) + ELLIPSIS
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
