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
    private const val MAX_SANITIZE_INPUT = 4096
    private const val ELLIPSIS = "\u2026"
    private const val MANUAL_CHECK_HINT = "Periksa server secara manual"
    private const val DEFAULT_UPLOAD_UNVERIFIED =
        "Upload tidak dapat diverifikasi: berkas tidak ditemukan di server setelah diunggah. Periksa server secara manual."
    private const val SERVER_DISCONNECTED = "Server terputus; transfer dibatalkan"
    private const val FILE_NOT_FOUND_PREFIX = "Berkas tidak ditemukan"
    private const val DEFAULT_IO_ERROR = "kesalahan I/O"

    private val CONTROL_CHARS_REGEX = Regex("""[\u0000-\u001F\u007F-\u009F]""")
    private val BIDI_FORMAT_CHARS_REGEX =
        Regex("""[\u202A-\u202E\u200E\u200F\u2066-\u2069\u061C\u200B\u2060\uFEFF\u00AD\u2061-\u2064\u206A-\u206F\u180E]""")
    private val ZERO_WIDTH_JOINER_BETWEEN_ALNUM_REGEX =
        Regex("""(?<=[A-Za-z0-9])[\u200C\u200D]+(?=[A-Za-z0-9])""")
    private val URL_CREDENTIALS_REGEX = Regex("""([a-zA-Z][a-zA-Z0-9+.-]{0,15}://)\S*@""")
    private val BARE_CREDENTIALS_REGEX = Regex("""\b[\w.\-]{1,64}:[^\s@/]+@""")
    private val AUTHORIZATION_REGEX = Regex(
        """\bauthorization\b["']?\s*[:=]\s*["']?(?:(?:bearer|basic|digest|negotiate|token)\s+)?[^\s"']+["']?""",
        RegexOption.IGNORE_CASE
    )
    private val SECRET_PAIR_REGEX = Regex(
        """(["']?)((?:[\w-]{0,40}(?:password|passwd|token|secret|api[-_]?key)[\w-]{0,40})|(?<![A-Za-z0-9])(?:[A-Za-z0-9]{1,20}[_-]){0,3}(?:pass|pwd)(?:[_-][A-Za-z0-9]{1,20}){0,3}(?![A-Za-z0-9]))(["']?)\s*[=:]\s*(?:"(?:[^"\\]|\\.)*+(?:"|\z)|'(?:[^'\\]|\\.)*+(?:'|\z)|[^\s&;,'")\]]+)""",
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

    private const val MAX_FILE_NOT_FOUND_INPUT = 2048
    private const val DEFAULT_MAX_FILE_NAME = 80
    private val INTERNAL_NOT_FOUND_PREFIX_REGEX = Regex(
        """^\s*(?:file|berkas)\s+tidak\s+ditemukan\s*:\s*""",
        RegexOption.IGNORE_CASE
    )
    private val ANDROID_FAILED_SUFFIX_REGEX = Regex(
        """\s*:\s*(?:open|close|read|write|stat|create|rename|delete|unlink|mkdir)\s+failed\b.*$""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val ERRNO_SUFFIX_REGEX = Regex(""": [A-Z]{4,}\b.*$""", RegexOption.DOT_MATCHES_ALL)
    private val EIO_WORD_REGEX = Regex("""\beio\b""")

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
            return describeFileNotFound(notFound)
        }

        return sanitize(error.message.orEmpty()).ifEmpty { DEFAULT_IO_ERROR }
    }

    /**
     * Membersihkan pesan mentah sebelum ditampilkan: masukan di atas 4096 karakter dipotong
     * (menjaga pasangan surrogate) lalu diberi elipsis di akhir, karakter kontrol diganti spasi,
     * karakter format/bidi/tak-terlihat dihapus (ZWJ/ZWNJ hanya dihapus bila diapit alfanumerik
     * ASCII agar emoji dan teks seperti Persia tetap utuh), lalu kredensial disamarkan.
     *
     * Batasan yang diterima: userinfo pada URL/kredensial tidak dibatasi panjangnya (masukan sudah
     * dibatasi 4096 karakter); pada URL berskema, '@' terakhir dalam rangkaian non-spasi dipakai
     * sehingga path yang berisi '@' ikut tersamar (sisi aman); nilai berkutip yang tak tertutup
     * menyamarkan sisa string (sisi aman); password tak berkutip yang mengandung spasi hanya
     * tersensor sampai spasi pertama; nilai seperti `token_count=5.txt` menjadi `token_count=***`
     * dibiarkan karena over-mask di sisi aman. Nama pengguna dengan frasa selain pola yang dikenal
     * tidak tersaring, dan path lengkap pada pesan umum tidak disaring.
     */
    fun sanitize(text: String): String {
        if (text.isEmpty()) return ""
        val truncated = text.length > MAX_SANITIZE_INPUT
        val bounded = if (truncated) {
            var end = MAX_SANITIZE_INPUT
            if (end > 0 && Character.isHighSurrogate(text[end - 1])) end -= 1
            text.substring(0, end)
        } else {
            text
        }
        var result = CONTROL_CHARS_REGEX.replace(bounded, " ")
        result = BIDI_FORMAT_CHARS_REGEX.replace(result, "")
        result = ZERO_WIDTH_JOINER_BETWEEN_ALNUM_REGEX.replace(result, "")
        result = URL_CREDENTIALS_REGEX.replace(result, "$1***@")
        result = AUTHORIZATION_REGEX.replace(result, "Authorization=***")
        result = SECRET_PAIR_REGEX.replace(result, "$1$2$3=***")
        result = BARE_CREDENTIALS_REGEX.replace(result, "***@")
        result = AUTH_USER_REGEX.replace(result, "$1 ***")
        result = FTP_USER_REGEX.replace(result, "USER ***")
        val cleaned = MULTI_SPACE_REGEX.replace(result, " ").trim()
        return if (truncated) cleaned + ELLIPSIS else cleaned
    }

    fun truncate(text: String, max: Int): String {
        if (max < 2) return ELLIPSIS
        if (text.length <= max) return text
        var end = max - 1
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end -= 1
        while (end > 0 && text[end - 1] in DANGLING_TAIL_CHARS) end -= 1
        return text.substring(0, end) + ELLIPSIS
    }

    fun truncateName(name: String, max: Int = DEFAULT_MAX_FILE_NAME): String {
        if (max < 8) return truncate(name, max)
        if (name.length <= max) return name
        val dotIndex = name.lastIndexOf('.')
        val ext = if (dotIndex > 0 && name.length - dotIndex <= 10) {
            name.substring(dotIndex)
        } else {
            ""
        }
        val rawTailLen = if (ext.isNotEmpty()) ext.length + 4 else 8
        val tailLen = rawTailLen.coerceAtMost(max - 2)
        val headLen = max - 1 - tailLen
        var head = name.take(headLen)
        if (head.isNotEmpty() && Character.isHighSurrogate(head.last())) {
            head = head.dropLast(1)
        }
        var tail = name.takeLast(tailLen)
        if (tail.isNotEmpty() && Character.isLowSurrogate(tail.first())) {
            tail = tail.drop(1)
        }
        return head + ELLIPSIS + tail
    }

    private fun describeFileNotFound(notFound: Throwable): String {
        val raw = notFound.message.orEmpty().take(MAX_FILE_NOT_FOUND_INPUT)
        val lower = raw.lowercase()
        val withoutPrefix = INTERNAL_NOT_FOUND_PREFIX_REGEX.replace(raw, "")
        val withoutFailedSuffix = ANDROID_FAILED_SUFFIX_REGEX.replace(withoutPrefix, "")
        val withoutParen = TRAILING_PAREN_REGEX.replace(withoutFailedSuffix, "")
        val nameStart = maxOf(withoutParen.lastIndexOf('/'), withoutParen.lastIndexOf('\\')) + 1
        val lastSegment = ERRNO_SUFFIX_REGEX.replace(withoutParen.substring(nameStart), "")
        val name = truncateName(sanitize(lastSegment))
        return when {
            lower.contains("permission denied") || lower.contains("eacces") ->
                if (name.isNotEmpty()) "Izin akses ditolak: $name" else "Izin akses ditolak"
            lower.contains("no space left") || lower.contains("enospc") ->
                "Ruang penyimpanan penuh"
            lower.contains("read-only file system") || lower.contains("erofs") ->
                "Penyimpanan hanya-baca"
            EIO_WORD_REGEX.containsMatchIn(lower) ||
                lower.contains("i/o error") ||
                lower.contains("input/output error") ||
                lower.contains("close failed") ->
                if (name.isNotEmpty()) {
                    "Kesalahan I/O (disk/penyimpanan) saat memproses: $name"
                } else {
                    "Kesalahan I/O (disk/penyimpanan)"
                }
            name.isNotEmpty() -> "$FILE_NOT_FOUND_PREFIX: $name"
            else -> FILE_NOT_FOUND_PREFIX
        }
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
