package com.wantox86.kangfilex.domain.thumbnail

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

object RemoteVideoLimits {
    const val BLOCK_SIZE = 64 * 1024

    /** Cache blok per berkas: 3 MiB. */
    const val CACHED_BLOCKS = 48

    /** Total byte yang boleh ditarik dari server untuk satu video. */
    const val MAX_BYTES = 24L * 1024 * 1024

    /** Batas waktu satu video, termasuk retriever yang menggantung. */
    const val TIMEOUT_MS = 20_000L

    /**
     * MKV/WebM: extractor Android menelusuri cluster sampai menemukan 20 keyframe untuk memilih frame
     * thumbnail (ratusan MB pada bitrate tinggi). Bacaan dibatasi ke awal berkas + ekor (Cues); di luar itu
     * dianggap akhir data sehingga penelusuran berhenti dengan keyframe terbaik yang sudah ada.
     */
    const val MATROSKA_HEAD_BYTES = 6L * 1024 * 1024
    const val MATROSKA_TAIL_BYTES = 4L * 1024 * 1024

    fun headLimit(name: String): Long =
        when (name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)) {
            "mkv", "webm" -> MATROSKA_HEAD_BYTES
            else -> Long.MAX_VALUE
        }

    const val MAX_SIDE = 4096
    const val MAX_PIXELS = 4096L * 2304

    /** Frame didekode ukuran penuh sebelum diperkecil: dimensi ekstrem tidak didekode sama sekali. */
    fun canDecodeFrame(width: Int, height: Int): Boolean =
        width in 1..MAX_SIDE && height in 1..MAX_SIDE && width.toLong() * height <= MAX_PIXELS
}

/**
 * Pembacaan acak berkas jarak jauh untuk `MediaDataSource`: per blok, cache LRU kecil, dengan batas total
 * byte dan batas waktu. Setelah [abort] (atau batas terlampaui) tidak ada lagi permintaan jaringan.
 */
class RemoteMediaReader(
    private val file: RemoteFile,
    val size: Long,
    private val blockSize: Int = RemoteVideoLimits.BLOCK_SIZE,
    private val cachedBlocks: Int = RemoteVideoLimits.CACHED_BLOCKS,
    private val maxBytes: Long = RemoteVideoLimits.MAX_BYTES,
    private val timeoutMs: Long = RemoteVideoLimits.TIMEOUT_MS,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Hanya [0, headLimit) dan [tailBytes] terakhir yang dibaca; sisanya dijawab -1 tanpa ke server. */
    private val headLimit: Long = Long.MAX_VALUE,
    private val tailBytes: Long = RemoteVideoLimits.MATROSKA_TAIL_BYTES
) {
    private val deadline = now() + timeoutMs

    /** `true` bila ada permintaan yang ditolak karena batas waktu atau [abort]: hasil decode tidak bisa dipercaya. */
    @Volatile
    var interrupted = false
        private set
    private val blocks = object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?) = size > cachedBlocks
    }

    @Volatile
    private var aborted = false

    /** Error dari server; pemanggil melemparnya ulang agar aturan koneksi (backoff) berlaku. */
    @Volatile
    var failure: Exception? = null
        private set

    var bytesFetched = 0L
        private set

    /** Aman dari thread mana pun dan tidak pernah blocking. */
    fun abort() {
        aborted = true
    }

    private var overBudget = false

    private val stopped: Boolean
        get() {
            // Batas byte = sifat berkas (permanen); batas waktu/abort = bisa berhasil di lain waktu.
            if (!overBudget && (aborted || now() >= deadline)) interrupted = true
            return aborted || overBudget || failure != null || now() >= deadline
        }

    /** Kontrak `MediaDataSource.readAt`: jumlah byte tersalin, 0 bila diminta 0, -1 bila EOF atau dihentikan. */
    @Synchronized
    fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (stopped || position < 0 || position >= size) return -1
        val tailStart = size - tailBytes
        val end = when {
            position >= tailStart -> size
            position < headLimit -> minOf(size, headLimit)
            else -> return -1
        }
        val wanted = minOf(length.toLong(), end - position).toInt()
        var done = 0
        while (done < wanted) {
            val at = position + done
            val block = block(at / blockSize) ?: return -1
            val from = (at % blockSize).toInt()
            val count = minOf(block.size - from, wanted - done)
            // Berkas lebih pendek dari listing.
            if (count <= 0) break
            System.arraycopy(block, from, buffer, offset + done, count)
            done += count
        }
        return if (done == 0 && wanted > 0) -1 else done
    }

    private fun block(index: Long): ByteArray? {
        blocks[index]?.let { return it }
        val start = index * blockSize
        val data = ByteArray(minOf(blockSize.toLong(), size - start).toInt())
        var filled = 0
        while (filled < data.size) {
            if (stopped) return null
            if (bytesFetched + (data.size - filled) > maxBytes) {
                overBudget = true
                return null
            }
            val count = try {
                file.read(start + filled, data, filled, data.size - filled)
            } catch (e: Exception) {
                failure = e
                return null
            }
            if (count <= 0) break
            filled += count
            bytesFetched += count
        }
        val result = if (filled == data.size) data else data.copyOf(filled)
        blocks[index] = result
        return result
    }
}

/** Video tidak selesai dalam batas waktu: bukan sifat berkas, boleh dicoba lagi (dibatasi [TimeoutRetries]). */
class VideoTimeoutException : ThumbnailTransientException("thumbnail video habis waktu")

/**
 * Decode satu video di thread sendiri. `null` = berkas memang tidak menghasilkan thumbnail (permanen).
 * Habis waktu melempar [VideoTimeoutException] (dari dalam blok pembacaan, sehingga koneksi tidak dihitung
 * sukses), apa pun yang sempat dikembalikan [decode] dari bacaan yang terpotong.
 */
suspend fun <T : Any> AbandonableCalls.decodeVideo(
    reader: RemoteMediaReader,
    timeoutMs: Long = RemoteVideoLimits.TIMEOUT_MS,
    decode: () -> T?
): T? {
    class Decoded(val value: T?)

    val result = runCatching { run(timeoutMs, reader::abort) { Decoded(decode()) } }
    val error = result.exceptionOrNull()
    if (error is CancellationException) throw error
    // Kegagalan baca lebih penting daripada keluhan retriever yang diakibatkannya.
    reader.failure?.let { throw it }
    if (error != null && !reader.interrupted) throw error
    val decoded = result.getOrNull()
    if (decoded == null || reader.interrupted) throw VideoTimeoutException()
    return decoded.value
}

/**
 * Membatasi unduh ulang video yang habis waktu: jeda yang membesar antar percobaan, dan setelah
 * [maxAttempts] kali menyerah selama proses hidup.
 */
class TimeoutRetries(
    private val maxAttempts: Int = 3,
    private val backoffMs: Long = 30_000,
    private val maxEntries: Int = 500,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private class Entry(val attempts: Int, val notBefore: Long)

    private val entries = LinkedHashMap<ThumbnailKey, Entry>(16, 0.75f, true)

    /** `false` = sudah menyerah. Masih dalam jeda = [ThumbnailTransientException], tanpa menyentuh server. */
    @Synchronized
    fun allow(key: ThumbnailKey): Boolean {
        val entry = entries[key] ?: return true
        if (entry.attempts >= maxAttempts) return false
        if (now() < entry.notBefore) throw ThumbnailTransientException("menunggu sebelum mencoba video lagi")
        return true
    }

    /** @return `true` bila masih boleh dicoba lagi nanti. */
    @Synchronized
    fun timedOut(key: ThumbnailKey): Boolean {
        val attempts = (entries[key]?.attempts ?: 0) + 1
        entries[key] = Entry(attempts, now() + backoffMs * attempts)
        if (entries.size > maxEntries) entries.remove(entries.keys.first())
        return attempts < maxAttempts
    }

    @Synchronized
    fun succeeded(key: ThumbnailKey) {
        entries.remove(key)
    }
}

/**
 * Menjalankan panggilan blocking yang tidak bisa diinterupsi di thread sendiri. Pemanggil berhenti menunggu
 * saat batas waktu (hasil `null`) atau dibatalkan; [abort] dipanggil agar pekerja cepat selesai. Pekerja yang
 * benar-benar menggantung ditinggalkan, jumlahnya dibatasi [maxThreads].
 */
class AbandonableCalls(maxThreads: Int = 3) {
    private val slots = Semaphore(maxThreads)

    suspend fun <T> run(timeoutMs: Long, abort: () -> Unit, block: () -> T): T? {
        if (!slots.tryAcquire()) throw ThumbnailTransientException("pekerja thumbnail video masih sibuk")
        val result = CompletableDeferred<Result<T>>()
        try {
            thread(name = "video-thumb", isDaemon = true) {
                // Slot dilepas sebelum hasil diumumkan agar panggilan berikutnya tidak ditolak.
                val outcome = try {
                    runCatching(block)
                } finally {
                    slots.release()
                }
                result.complete(outcome)
            }
        } catch (e: Throwable) {
            slots.release()
            throw e
        }
        try {
            return withTimeoutOrNull(timeoutMs) { result.await() }?.getOrThrow()
        } finally {
            if (!result.isCompleted) abort()
        }
    }
}
