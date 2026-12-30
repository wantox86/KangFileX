package com.wantox86.kangfilex.domain.thumbnail

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

sealed interface ThumbnailResult<out T> {
    data class Ready<T>(val value: T) : ThumbnailResult<T>

    /** Berkas rusak / format tidak didukung: pemanggil menampilkan ikon biasa. */
    data object Unavailable : ThumbnailResult<Nothing>
}

/** Hasil baca header. [heavy] = butuh memori besar, dijalankan satu per satu. */
class PreparedDecode<T>(val heavy: Boolean = false, val run: () -> T?)

/**
 * Cache memori LRU + pembatas konkurensi decode.
 *
 * - Permintaan yang dibatalkan saat masih antre (baris sudah tergulung) tidak pernah di-decode.
 * - Decode yang sudah berjalan tidak bisa dihentikan; hasilnya tetap disimpan ke cache, dan izin semaphore
 *   baru dilepas setelah ia benar-benar selesai sehingga batas konkurensi tetap jujur.
 * - Decode berat ([PreparedDecode.heavy]) tidak pernah berjalan berbarengan; selama antre ia tidak memegang
 *   izin, sehingga berkas kecil tetap dilayani.
 * - [serialVideo]: video berjalan satu per satu di jalur sendiri, tanpa memegang izin gambar.
 * - Kegagalan ikut di-cache (dibatasi [maxFailures]) agar berkas rusak tidak dicoba berulang saat scroll.
 */
class ThumbnailRepository<T : Any>(
    private val maxBytes: Long,
    private val sizeOf: (T) -> Long,
    private val prepare: suspend (ThumbnailRequest) -> PreparedDecode<T>,
    maxConcurrent: Int = 2,
    private val maxFailures: Int = 500,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    serialVideo: Boolean = false
) {
    private val permits = Semaphore(maxConcurrent)
    private val heavyLane = Mutex()
    private val videoLane = if (serialVideo) Mutex() else null
    private val lock = Any()
    private val entries = LinkedHashMap<ThumbnailKey, T>(16, 0.75f, true)
    private val failures = LinkedHashMap<ThumbnailKey, Unit>(16, 0.75f, true)
    private var usedBytes = 0L

    /** Hanya cache (aman dipanggil di main thread); `null` = belum diketahui. */
    fun peek(key: ThumbnailKey): ThumbnailResult<T>? = synchronized(lock) {
        entries[key]?.let { ThumbnailResult.Ready(it) }
            ?: if (failures[key] != null) ThumbnailResult.Unavailable else null
    }

    suspend fun load(request: ThumbnailRequest): ThumbnailResult<T> {
        peek(request.key)?.let { return it }
        if (videoLane != null && request.kind == MediaKind.VIDEO) {
            return videoLane.withLock {
                peek(request.key) ?: withContext(dispatcher) {
                    checkNotNull(attempt(request) { store(request.key, prepare(request).run()) })
                }
            }
        }
        var heavy: PreparedDecode<T>? = null
        val result = permits.withPermit {
            // Pane lain bisa sudah men-decode berkas yang sama selagi antre.
            peek(request.key) ?: withContext(dispatcher) {
                attempt(request) {
                    val prepared = prepare(request)
                    if (prepared.heavy) {
                        heavy = prepared
                        null
                    } else {
                        store(request.key, prepared.run())
                    }
                }
            }
        }
        if (result != null) return result
        val prepared = checkNotNull(heavy)
        return heavyLane.withLock {
            permits.withPermit {
                peek(request.key) ?: withContext(dispatcher) {
                    checkNotNull(attempt(request) { store(request.key, prepared.run()) })
                }
            }
        }
    }

    fun clear() = synchronized(lock) {
        entries.clear()
        failures.clear()
        usedBytes = 0L
    }

    private inline fun attempt(
        request: ThumbnailRequest,
        block: () -> ThumbnailResult<T>?
    ): ThumbnailResult<T>? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: ThumbnailTransientException) {
            ThumbnailResult.Unavailable
        } catch (_: Exception) {
            store(request.key, null)
        } catch (_: OutOfMemoryError) {
            // Sementara (bukan sifat berkas): jangan di-cache sebagai gagal.
            ThumbnailResult.Unavailable
        }

    private fun store(key: ThumbnailKey, value: T?): ThumbnailResult<T> = synchronized(lock) {
        if (value == null) {
            failures[key] = Unit
            if (failures.size > maxFailures) failures.remove(failures.keys.first())
            return ThumbnailResult.Unavailable
        }
        entries.put(key, value)?.let { usedBytes -= sizeOf(it) }
        usedBytes += sizeOf(value)
        val eldest = entries.entries.iterator()
        while (usedBytes > maxBytes && eldest.hasNext()) {
            usedBytes -= sizeOf(eldest.next().value)
            eldest.remove()
        }
        ThumbnailResult.Ready(value)
    }
}
