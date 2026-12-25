package com.wantox86.kangfilex.domain.thumbnail

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

sealed interface ThumbnailResult<out T> {
    data class Ready<T>(val value: T) : ThumbnailResult<T>

    /** Berkas rusak / format tidak didukung: pemanggil menampilkan ikon biasa. */
    data object Unavailable : ThumbnailResult<Nothing>
}

/**
 * Cache memori LRU + pembatas konkurensi decode.
 *
 * - Permintaan yang dibatalkan saat masih antre (baris sudah tergulung) tidak pernah di-decode.
 * - Decode yang sudah berjalan tidak bisa dihentikan; hasilnya tetap disimpan ke cache, dan izin semaphore
 *   baru dilepas setelah ia benar-benar selesai sehingga batas konkurensi tetap jujur.
 * - Kegagalan ikut di-cache (dibatasi [maxFailures]) agar berkas rusak tidak dicoba berulang saat scroll.
 */
class ThumbnailRepository<T : Any>(
    private val maxBytes: Long,
    private val sizeOf: (T) -> Long,
    private val decode: (ThumbnailRequest) -> T?,
    maxConcurrent: Int = 2,
    private val maxFailures: Int = 500,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val permits = Semaphore(maxConcurrent)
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
        return permits.withPermit {
            // Pane lain bisa sudah men-decode berkas yang sama selagi antre.
            peek(request.key) ?: withContext(dispatcher) { decodeAndStore(request) }
        }
    }

    fun clear() = synchronized(lock) {
        entries.clear()
        failures.clear()
        usedBytes = 0L
    }

    private fun decodeAndStore(request: ThumbnailRequest): ThumbnailResult<T> {
        val value = try {
            decode(request)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            // Sementara (bukan sifat berkas): jangan di-cache sebagai gagal.
            return ThumbnailResult.Unavailable
        }
        synchronized(lock) {
            if (value == null) {
                failures[request.key] = Unit
                if (failures.size > maxFailures) failures.remove(failures.keys.first())
                return ThumbnailResult.Unavailable
            }
            entries.put(request.key, value)?.let { usedBytes -= sizeOf(it) }
            usedBytes += sizeOf(value)
            val eldest = entries.entries.iterator()
            while (usedBytes > maxBytes && eldest.hasNext()) {
                usedBytes -= sizeOf(eldest.next().value)
                eldest.remove()
            }
        }
        return ThumbnailResult.Ready(value!!)
    }
}
