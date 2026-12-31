package com.wantox86.kangfilex.domain.stream

import com.wantox86.kangfilex.domain.thumbnail.RemoteFile
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Pembaca acak dengan cache blok dan read-ahead adaptif untuk streaming. Berkas dibuka malas pada baca pertama.
 * Bila baca gagal, buka ulang SATU kali (koneksi idle diputus server); bila tetap gagal, pembaca mati dan semua
 * baca berikutnya langsung gagal (tidak menggantung, tidak mengulang login).
 *
 * Read-ahead: nol setelah seek, naik satu blok tiap blok berurutan, dan dibatasi oleh laju terukur (kira-kira
 * [lookaheadMs] ke depan) supaya jaringan lambat tidak menarik data yang tidak terpakai.
 *
 * [read] dipanggil dari satu thread (handler milik fd); [close] aman dari thread mana pun dan tidak blocking.
 */
class ReadAheadReader(
    val size: Long,
    private val open: () -> RemoteFile,
    private val pool: BlockPool = BlockPool(DEFAULT_BLOCK_SIZE),
    /** Batas blok di cache; boleh berubah (anggaran dibagi antar stream). */
    private val cacheLimit: () -> Int = { MAX_CACHED_BLOCKS },
    private val prefetchBlocks: Int = 6,
    threads: Int = 4,
    private val readTimeoutMs: Long = 25_000,
    private val maxReconnects: Int = 5,
    private val lookaheadMs: Long = 2_000,
    private val nanoTime: () -> Long = System::nanoTime,
    private val onDead: () -> Unit = {},
    private val closeAsync: (Closeable) -> Unit = { target ->
        kotlin.concurrent.thread(name = "smb-stream-close", isDaemon = true) { runCatching { target.close() } }
    }
) : Closeable {
    private class Block(val data: ByteArray, val length: Int)

    private val blockSize = pool.blockSize

    private val executor = ThreadPoolExecutor(
        threads, threads, 30, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>()
    ) { r -> Thread(r, "smb-stream-read").apply { isDaemon = true } }.apply { allowCoreThreadTimeOut(true) }

    /** Juga lock untuk menyalin/mendaur ulang buffer. Tidak pernah dipegang selama I/O. */
    private val blocks = LinkedHashMap<Long, FutureTask<Block>>(32, 0.75f, true)

    /** Panjang deret berurutan yang berakhir di tiap blok yang diminta (player bisa membaca di dua posisi). */
    private val runs = LinkedHashMap<Long, Int>(32, 0.75f, true)

    private val connectionLock = Any()
    @Volatile private var file: RemoteFile? = null
    private var reconnects = 0
    private var bytesSinceOpen = 0L

    private val meterLock = Any()
    private var activeFetches = 0
    private var meterStart = 0L
    private var bytesPerSecond = 0.0

    @Volatile private var closed = false

    @Volatile var isDead = false
        private set
    @Volatile var bytesFetched = 0L
        private set
    var bytesServed = 0L
        private set

    @Throws(IOException::class)
    fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        check()
        if (position < 0) throw IOException("posisi tidak valid")
        if (position >= size || length <= 0) return 0
        val wanted = minOf(length.toLong(), size - position).toInt()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readTimeoutMs)
        var done = 0
        while (done < wanted) {
            val at = position + done
            val index = at / blockSize
            val block = await(schedule(index), deadline)
            val from = (at % blockSize).toInt()
            val count = minOf(block.length - from, wanted - done)
            if (count <= 0) throw IOException("berkas lebih pendek dari seharusnya")
            synchronized(blocks) {
                // Setelah close() buffer sudah kembali ke pool dan bisa dipakai stream lain.
                check()
                System.arraycopy(block.data, from, buffer, offset + done, count)
            }
            done += count
        }
        bytesServed += done
        return done
    }

    private fun check() {
        if (closed) throw IOException("stream sudah ditutup")
        if (isDead) throw IOException("koneksi ke server terputus")
    }

    private fun die() {
        if (isDead || closed) return
        isDead = true
        onDead()
    }

    private fun await(task: FutureTask<Block>, deadline: Long): Block =
        try {
            task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        } catch (e: TimeoutException) {
            die()
            close()
            throw IOException("waktu baca habis")
        } catch (e: CancellationException) {
            throw IOException("stream sudah ditutup")
        } catch (e: ExecutionException) {
            throw IOException("baca dari server gagal")
        }

    /** Blok yang diminta, plus read-ahead sesuai panjang deret berurutan. */
    private fun schedule(index: Long): FutureTask<Block> = synchronized(blocks) {
        check()
        val sequential = blocks.containsKey(index) || blocks.containsKey(index - 1)
        if (!sequential) {
            // Seek: antrean read-ahead lama dibuang agar posisi baru tidak menunggu di belakangnya.
            val iterator = blocks.entries.iterator()
            while (iterator.hasNext()) {
                val task = iterator.next().value
                if (!task.isDone && executor.remove(task)) iterator.remove()
            }
        }
        val run = runs[index] ?: (runs[index - 1]?.plus(1) ?: 0)
        runs[index] = run
        while (runs.size > MAX_CACHED_BLOCKS) runs.remove(runs.keys.first())

        val wanted = submit(index)
        val window = minOf(run, prefetchBlocks, bandwidthWindow())
        val last = (size - 1) / blockSize
        for (next in index + 1..minOf(last, index + window)) submit(next)

        val limit = maxOf(2, cacheLimit())
        val iterator = blocks.entries.iterator()
        while (blocks.size > limit && iterator.hasNext()) {
            val task = iterator.next().value
            if (task !== wanted && task.isDone) {
                iterator.remove()
                recycle(task)
            }
        }
        wanted
    }

    /** Hanya dipanggil sambil memegang [blocks] dan untuk task yang sudah selesai. */
    private fun recycle(task: FutureTask<Block>) {
        if (!task.isDone || task.isCancelled) return
        runCatching { pool.give(task.get().data) }
    }

    private fun submit(index: Long): FutureTask<Block> {
        blocks[index]?.let { return it }
        val task = FutureTask { fetch(index) }
        blocks[index] = task
        executor.execute(task)
        return task
    }

    private fun bandwidthWindow(): Int = synchronized(meterLock) {
        if (bytesPerSecond <= 0.0) return Int.MAX_VALUE
        (bytesPerSecond * lookaheadMs / 1000.0 / blockSize).toInt().coerceAtLeast(1)
    }

    private fun meterBegin() = synchronized(meterLock) {
        if (activeFetches++ == 0) meterStart = nanoTime()
    }

    /** Laju gabungan semua thread: byte yang selesai dibagi waktu sejak blok sebelumnya selesai. */
    private fun meterEnd(bytes: Int) = synchronized(meterLock) {
        activeFetches--
        if (bytes <= 0) return@synchronized
        val now = nanoTime()
        val elapsed = now - meterStart
        meterStart = now
        if (elapsed <= 0) return@synchronized
        val sample = bytes * 1e9 / elapsed
        bytesPerSecond = if (bytesPerSecond == 0.0) sample else bytesPerSecond * 0.5 + sample * 0.5
    }

    private fun fetch(index: Long): Block {
        var data: ByteArray? = null
        var measured = 0
        meterBegin()
        try {
            val start = index * blockSize
            val length = minOf(blockSize.toLong(), size - start).toInt()
            val buffer = pool.take().also { data = it }
            var retried = false
            var filled = 0
            while (filled < length) {
                check()
                val remote = acquire()
                val count = try {
                    remote.read(start + filled, buffer, filled, length - filled)
                } catch (e: Exception) {
                    discard(remote)
                    if (retried) {
                        die()
                        throw e
                    }
                    retried = true
                    continue
                }
                if (count <= 0) throw IOException("akhir berkas lebih awal")
                filled += count
                synchronized(connectionLock) {
                    bytesFetched += count
                    bytesSinceOpen += count
                    // Koneksi ini terbukti jalan: jatah sambung ulang pulih (film panjang di WiFi jelek).
                    if (bytesSinceOpen >= RECOVERY_BLOCKS.toLong() * blockSize) reconnects = 1
                }
            }
            measured = length
            return Block(buffer, length)
        } catch (e: Throwable) {
            // Blok gagal tidak disimpan di cache.
            synchronized(blocks) { blocks.remove(index) }
            data?.let(pool::give)
            throw e
        } finally {
            meterEnd(measured)
        }
    }

    private fun acquire(): RemoteFile = synchronized(connectionLock) {
        check()
        file?.let { return it }
        if (reconnects > maxReconnects) {
            die()
            throw IOException("terlalu sering terputus")
        }
        val fresh = try {
            open()
        } catch (e: Exception) {
            die()
            throw e
        }
        reconnects++
        bytesSinceOpen = 0
        file = fresh
        // close() tidak memegang lock ini; periksa lagi setelah dipasang.
        if (closed) {
            file = null
            closeAsync(fresh)
            throw IOException("stream sudah ditutup")
        }
        fresh
    }

    private fun discard(broken: RemoteFile) = synchronized(connectionLock) {
        if (file === broken) {
            file = null
            closeAsync(broken)
        }
    }

    /**
     * Tanpa [connectionLock]: tidak boleh ikut menunggu connect yang sedang macet.
     *
     * Thread pembaca TIDAK di-interrupt: smbj mengubah interrupt menjadi error transport, padahal koneksinya
     * dipakai bersama fd lain. Baca/connect yang sedang jalan dibiarkan selesai, hasilnya dibuang.
     */
    override fun close() {
        synchronized(blocks) {
            if (closed) return
            closed = true
            executor.shutdown()
            executor.queue.clear()
            blocks.values.forEach {
                recycle(it)
                // Bangunkan read() yang menunggu; untuk task yang sudah selesai tidak berefek.
                it.cancel(false)
            }
            blocks.clear()
            runs.clear()
        }
        file?.let(closeAsync)
        file = null
    }

    companion object {
        const val DEFAULT_BLOCK_SIZE = 512 * 1024

        /** 24 MiB: player membaca audio dan video di posisi berjarak beberapa MB; cache kecil = unduh dobel. */
        const val MAX_CACHED_BLOCKS = 48

        private const val RECOVERY_BLOCKS = 16
    }
}
