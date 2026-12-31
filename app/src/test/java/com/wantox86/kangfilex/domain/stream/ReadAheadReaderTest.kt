package com.wantox86.kangfilex.domain.stream

import com.wantox86.kangfilex.domain.thumbnail.RemoteFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class ReadAheadReaderTest {
    private val block = 64
    private val content = ByteArray(64 * 40) { (it % 251).toByte() }
    private var opens = 0
    private var closes = 0
    private val requested = Collections.synchronizedSet(sortedSetOf<Long>())

    @Volatile private var failReads = 0
    @Volatile private var serverDown = false
    /** Waktu palsu yang dimajukan tiap baca server. */
    @Volatile private var clock = 0L
    @Volatile private var readCostNanos = 0L

    private fun open(): RemoteFile {
        opens++
        if (serverDown) throw IOException("down")
        return object : RemoteFile {
            override fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                if (serverDown || failReads-- > 0) throw IOException("putus")
                requested.add(fileOffset / block)
                clock += readCostNanos
                content.copyInto(buffer, offset, fileOffset.toInt(), fileOffset.toInt() + length)
                return length
            }

            override fun close() {
                closes++
            }
        }
    }

    private fun reader(pool: BlockPool = BlockPool(block), cached: Int = 8) = ReadAheadReader(
        size = content.size.toLong(), open = ::open, pool = pool, cacheLimit = { cached }, prefetchBlocks = 6,
        threads = 1, lookaheadMs = 1_000, nanoTime = { clock }, closeAsync = { it.close() }
    )

    private fun ReadAheadReader.bytes(position: Long, length: Int): ByteArray {
        val buffer = ByteArray(length)
        return buffer.copyOf(read(position, buffer, 0, length))
    }

    /** Menunggu read-ahead yang antre (satu thread: FIFO). */
    private fun settle() = Thread.sleep(100)

    @Test
    fun sequentialAndSeekReturnExactBytesWithSmallCache() {
        val pool = BlockPool(block)
        reader(pool, cached = 3).use { r ->
            assertArrayEquals(content.copyOfRange(0, 1000), r.bytes(0, 1000))
            assertArrayEquals(content.copyOfRange(2500, 2560), r.bytes(2500, 500))
            assertArrayEquals(content.copyOfRange(10, 20), r.bytes(10, 10))
            assertEquals(0, r.bytes(content.size.toLong(), 10).size)
        }
        assertEquals(1, opens)
        assertEquals(1, closes)
    }

    @Test
    fun evictedAndClosedBuffersReturnToPool() {
        val pool = BlockPool(block, maxFree = 100)
        val r = reader(pool, cached = 4)
        for (i in 0 until 20) r.bytes(i * block.toLong(), block)
        settle()
        // Tanpa daur ulang akan ada ~20 buffer terpisah; yang hidup dibatasi cache + window.
        r.close()
        assertTrue("free=${pool.freeCount}", pool.freeCount in 1..12)
    }

    @Test
    fun seekDoesNotReadAheadAndWindowGrowsWithSequentialBlocks() {
        reader(cached = 40).use { r ->
            r.bytes(20L * block, 10)
            settle()
            assertEquals(setOf(20L), requested.toSet())
            r.bytes(21L * block, 10)
            settle()
            assertEquals(setOf(20L, 21L, 22L), requested.toSet())
            r.bytes(22L * block, 10)
            settle()
            assertEquals(setOf(20L, 21L, 22L, 23L, 24L), requested.toSet())
        }
    }

    @Test
    fun slowLinkLimitsReadAhead() {
        // 64 byte per 2 detik, lihat ke depan 1 detik: paling banyak satu blok.
        readCostNanos = 2_000_000_000L
        reader(cached = 40).use { r ->
            for (i in 0 until 6) {
                r.bytes(i * block.toLong(), 10)
                settle()
            }
        }
        assertEquals((0L..6L).toSet(), requested.toSet())
    }

    @Test
    fun reconnectsOnceAfterDroppedConnection() {
        reader().use { r ->
            r.bytes(0, 10)
            failReads = 1
            assertArrayEquals(content.copyOfRange(1000, 1010), r.bytes(1000, 10))
        }
        assertEquals(2, opens)
    }

    @Test
    fun serverDownFailsAndStaysDeadWithoutRetryingLogin() {
        reader().use { r ->
            r.bytes(0, 10)
            serverDown = true
            assertThrows(IOException::class.java) { r.bytes(1000, 10) }
            assertTrue(r.isDead)
            val after = opens
            assertThrows(IOException::class.java) { r.bytes(1500, 10) }
            assertThrows(IOException::class.java) { r.bytes(0, 10) }
            assertEquals(after, opens)
        }
    }

    @Test
    fun hungServerTimesOutInsteadOfHanging() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val r = ReadAheadReader(
            size = 100, pool = BlockPool(block), readTimeoutMs = 200,
            open = {
                object : RemoteFile {
                    override fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                        gate.await()
                        return length
                    }

                    override fun close() = Unit
                }
            }
        )
        val started = System.nanoTime()
        assertThrows(IOException::class.java) { r.bytes(0, 10) }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000)
        assertTrue(r.isDead || runCatching { r.bytes(0, 1) }.isFailure)
        gate.countDown()
    }

    @Test
    fun readAfterCloseFails() {
        val r = reader()
        r.close()
        assertThrows(IOException::class.java) { r.bytes(0, 10) }
        assertEquals(0, opens)
    }

    @Test
    fun closeDoesNotInterruptReadInFlightAndWakesWaiter() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val remote = object : RemoteFile {
            override fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                started.countDown()
                try {
                    release.await()
                } catch (e: InterruptedException) {
                    interrupted.set(true)
                }
                finished.countDown()
                return length
            }

            override fun close() = Unit
        }
        val reader = ReadAheadReader(
            size = content.size.toLong(), open = { remote }, pool = BlockPool(block), threads = 1,
            closeAsync = { it.close() }
        )
        var error: Throwable? = null
        val waiter = thread { error = runCatching { reader.read(0, ByteArray(10), 0, 10) }.exceptionOrNull() }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        reader.close()
        // read() yang menunggu gagal segera, bukan setelah batas waktu baca.
        waiter.join(5_000)
        assertTrue(error is IOException)
        release.countDown()
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertEquals(false, interrupted.get())
    }

    @Test
    fun reconnectBudgetRecoversAfterProgress() {
        val small = 4
        val data = ByteArray(small * 16 * 40) { it.toByte() }
        var reads = 0
        var connections = 0
        val reader = ReadAheadReader(
            size = data.size.toLong(),
            open = {
                connections++
                object : RemoteFile {
                    override fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                        // Putus sekali tiap 20 blok, lebih sering daripada jatah tetap.
                        if (++reads % 20 == 0) throw IOException("putus")
                        data.copyInto(buffer, offset, fileOffset.toInt(), fileOffset.toInt() + length)
                        return length
                    }

                    override fun close() = Unit
                }
            },
            pool = BlockPool(small), threads = 1, prefetchBlocks = 0, maxReconnects = 2,
            closeAsync = { it.close() }
        )
        reader.use {
            val buffer = ByteArray(data.size)
            assertEquals(data.size, it.read(0, buffer, 0, data.size))
            assertArrayEquals(data, buffer)
        }
        assertTrue(connections > 10)
    }
}
