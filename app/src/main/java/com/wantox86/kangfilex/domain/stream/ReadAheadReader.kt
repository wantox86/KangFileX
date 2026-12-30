package com.wantox86.kangfilex.domain.stream

import com.wantox86.kangfilex.domain.thumbnail.RemoteFile
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Berkas jarak jauh yang bisa di-stream: tiap [openStream] = koneksi baru, ditutup lewat [RemoteFile.close]. */
interface RemoteStreamSource {
    /** Blocking (menyambung ke server). */
    fun openStream(path: String): RemoteFile
}

/**
 * Pembaca acak dengan cache blok dan read-ahead untuk streaming. Koneksi dibuka malas pada baca pertama.
 * Bila baca gagal, sambung ulang SATU kali (koneksi idle diputus server); bila tetap gagal, pembaca mati dan
 * semua baca berikutnya langsung gagal (tidak menggantung, tidak mengulang login).
 *
 * [read] dipanggil dari satu thread (handler milik fd); [close] aman dari thread mana pun dan tidak blocking.
 */
class ReadAheadReader(
    val size: Long,
    private val open: () -> RemoteFile,
    private val blockSize: Int = 512 * 1024,
    /** 24 MiB: player membaca audio dan video di posisi yang berjarak beberapa MB; cache kecil = unduh dobel. */
    private val cachedBlocks: Int = 48,
    private val prefetchBlocks: Int = 6,
    threads: Int = 4,
    private val readTimeoutMs: Long = 25_000,
    private val maxReconnects: Int = 5,
    private val closeAsync: (Closeable) -> Unit = { target ->
        kotlin.concurrent.thread(name = "smb-stream-close", isDaemon = true) { runCatching { target.close() } }
    }
) : Closeable {
    private val executor = ThreadPoolExecutor(
        threads, threads, 30, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>()
    ) { r -> Thread(r, "smb-stream-read").apply { isDaemon = true } }.apply { allowCoreThreadTimeOut(true) }

    private val blocks = LinkedHashMap<Long, FutureTask<ByteArray>>(32, 0.75f, true)

    private val connectionLock = Any()
    @Volatile private var connection: RemoteFile? = null
    private var reconnects = 0

    @Volatile private var closed = false
    @Volatile private var dead = false

    @Volatile var bytesFetched = 0L
        private set
    var bytesServed = 0L
        private set
    var reads = 0L
        private set

    @Throws(IOException::class)
    fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        check()
        if (position < 0) throw IOException("posisi tidak valid")
        if (position >= size || length <= 0) return 0
        reads++
        val wanted = minOf(length.toLong(), size - position).toInt()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readTimeoutMs)
        var done = 0
        while (done < wanted) {
            val at = position + done
            val index = at / blockSize
            val data = await(schedule(index), deadline)
            val from = (at % blockSize).toInt()
            val count = minOf(data.size - from, wanted - done)
            if (count <= 0) throw IOException("berkas lebih pendek dari seharusnya")
            System.arraycopy(data, from, buffer, offset + done, count)
            done += count
        }
        bytesServed += done
        return done
    }

    private fun check() {
        if (closed) throw IOException("stream sudah ditutup")
        if (dead) throw IOException("koneksi ke server terputus")
    }

    private fun await(task: FutureTask<ByteArray>, deadline: Long): ByteArray =
        try {
            task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        } catch (e: TimeoutException) {
            dead = true
            close()
            throw IOException("waktu baca habis")
        } catch (e: ExecutionException) {
            throw IOException("baca dari server gagal")
        }

    /** Blok yang diminta, plus read-ahead bila polanya berurutan. */
    private fun schedule(index: Long): FutureTask<ByteArray> = synchronized(blocks) {
        // Berurutan terhadap posisi baca mana pun yang masih di cache (player bisa membaca di dua posisi).
        val sequential = blocks.containsKey(index) || blocks.containsKey(index - 1)
        if (!sequential) {
            // Seek: antrean read-ahead lama dibuang agar posisi baru tidak menunggu di belakangnya.
            val iterator = blocks.entries.iterator()
            while (iterator.hasNext()) {
                val task = iterator.next().value
                if (!task.isDone && executor.remove(task)) iterator.remove()
            }
        }
        val wanted = submit(index)
        if (sequential) {
            val last = (size - 1) / blockSize
            for (next in index + 1..minOf(last, index + prefetchBlocks)) submit(next)
        }
        val iterator = blocks.entries.iterator()
        while (blocks.size > cachedBlocks && iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value !== wanted && entry.value.isDone) iterator.remove()
        }
        wanted
    }

    private fun submit(index: Long): FutureTask<ByteArray> {
        blocks[index]?.let { return it }
        val task = FutureTask { fetch(index) }
        blocks[index] = task
        executor.execute(task)
        return task
    }

    private fun fetch(index: Long): ByteArray {
        try {
            val start = index * blockSize
            val data = ByteArray(minOf(blockSize.toLong(), size - start).toInt())
            var retried = false
            var filled = 0
            while (filled < data.size) {
                check()
                val file = acquire()
                val count = try {
                    file.read(start + filled, data, filled, data.size - filled)
                } catch (e: Exception) {
                    discard(file)
                    if (retried) {
                        dead = true
                        throw e
                    }
                    retried = true
                    continue
                }
                if (count <= 0) throw IOException("akhir berkas lebih awal")
                filled += count
                synchronized(connectionLock) { bytesFetched += count }
            }
            return data
        } catch (e: Throwable) {
            // Blok gagal tidak disimpan di cache.
            synchronized(blocks) { blocks.remove(index) }
            throw e
        }
    }

    private fun acquire(): RemoteFile = synchronized(connectionLock) {
        check()
        connection?.let { return it }
        if (reconnects > maxReconnects) {
            dead = true
            throw IOException("terlalu sering terputus")
        }
        val fresh = try {
            open()
        } catch (e: Exception) {
            dead = true
            throw e
        }
        reconnects++
        if (closed) {
            closeAsync(fresh)
            throw IOException("stream sudah ditutup")
        }
        connection = fresh
        fresh
    }

    private fun discard(broken: RemoteFile) = synchronized(connectionLock) {
        if (connection === broken) {
            connection = null
            closeAsync(broken)
        }
    }

    /** Tanpa lock: tidak boleh ikut menunggu connect yang sedang macet. */
    override fun close() {
        closed = true
        executor.shutdownNow()
        connection?.let(closeAsync)
        connection = null
    }
}
