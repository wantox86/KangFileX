package com.wantox86.kangfilex.domain.vfs

import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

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

/**
 * Penanda konteks coroutine: operasi provider yang berjalan di bawahnya boleh diputus paksa saat coroutine
 * dibatalkan, HANYA pada koneksi yang sedang dipakai operasi itu sendiri. Dipakai cleanup file parsial supaya
 * batas waktunya benar-benar membatasi tanpa mengganggu operasi lain pada provider yang sama.
 */
object AbortIoOnCancel : AbstractCoroutineContextElement(Key) {
    object Key : CoroutineContext.Key<AbortIoOnCancel>
}

/**
 * Executor bersama untuk abort paksa (penutupan soket bisa blocking; jangan di thread UI/watchdog). Thread dibuat
 * sesuai kebutuhan sehingga satu penutupan yang menggantung tidak menyumbat abort lain.
 */
object AbortExecutor {
    private val counter = AtomicInteger()
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "transfer-abort-${counter.incrementAndGet()}").apply { isDaemon = true }
    }

    fun execute(action: () -> Unit) {
        pool.execute { runCatching(action) }
    }
}
