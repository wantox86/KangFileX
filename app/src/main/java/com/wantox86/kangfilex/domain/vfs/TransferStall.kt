package com.wantox86.kangfilex.domain.vfs

import java.net.SocketTimeoutException

/**
 * Stream transfer yang bisa dihentikan paksa dari thread lain (mis. saat pengguna menekan Cancel
 * ketika read/write sedang menggantung di soket). [abort] harus aman dipanggil dari thread mana pun,
 * idempoten, dan membuat operasi blocking yang sedang berjalan lepas dengan exception.
 * Setelah [abort], stream tidak bisa dipakai lagi (koneksi dibangun ulang untuk transfer berikutnya).
 */
interface AbortableStream {
    fun abort()
}

/**
 * Transfer berhenti karena server tidak mengirim/menerima data selama [timeoutMs] milidetik.
 * Turunan [SocketTimeoutException] supaya pemanggil lama yang mengenali timeout jaringan tetap cocok.
 */
class TransferStalledException(
    val timeoutMs: Long,
    cause: Throwable? = null
) : SocketTimeoutException(
    "Transfer terhenti: tidak ada data dari server selama ${(timeoutMs + 999L) / 1000L} detik"
) {
    init {
        if (cause != null) initCause(cause)
    }
}
