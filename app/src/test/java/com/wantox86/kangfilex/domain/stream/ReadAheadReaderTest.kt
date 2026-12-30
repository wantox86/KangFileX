package com.wantox86.kangfilex.domain.stream

import com.wantox86.kangfilex.domain.thumbnail.RemoteFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class ReadAheadReaderTest {
    private val content = ByteArray(1000) { (it % 251).toByte() }
    private var opens = 0
    private var closes = 0

    @Volatile private var failReads = 0
    @Volatile private var serverDown = false

    private fun open(): RemoteFile {
        opens++
        if (serverDown) throw IOException("down")
        return object : RemoteFile {
            override fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                if (serverDown || failReads-- > 0) throw IOException("putus")
                val n = minOf(length, 7, content.size - fileOffset.toInt())
                content.copyInto(buffer, offset, fileOffset.toInt(), fileOffset.toInt() + n)
                return n
            }

            override fun close() {
                closes++
            }
        }
    }

    private fun reader() = ReadAheadReader(
        content.size.toLong(), ::open, blockSize = 64, cachedBlocks = 4, prefetchBlocks = 2, threads = 1,
        closeAsync = { it.close() }
    )

    private fun ReadAheadReader.bytes(position: Long, length: Int): ByteArray {
        val buffer = ByteArray(length)
        return buffer.copyOf(read(position, buffer, 0, length))
    }

    @Test
    fun sequentialAndSeekReturnExactBytes() {
        reader().use { r ->
            assertArrayEquals(content.copyOfRange(0, 200), r.bytes(0, 200))
            assertArrayEquals(content.copyOfRange(900, 1000), r.bytes(900, 500))
            assertArrayEquals(content.copyOfRange(10, 20), r.bytes(10, 10))
            assertEquals(0, r.bytes(1000, 10).size)
        }
        assertEquals(1, opens)
        assertEquals(1, closes)
    }

    @Test
    fun reconnectsOnceAfterDroppedConnection() {
        reader().use { r ->
            r.bytes(0, 10)
            failReads = 1
            assertArrayEquals(content.copyOfRange(500, 510), r.bytes(500, 10))
        }
        assertEquals(2, opens)
    }

    @Test
    fun serverDownFailsAndStaysDeadWithoutRetryingLogin() {
        reader().use { r ->
            r.bytes(0, 10)
            serverDown = true
            assertThrows(IOException::class.java) { r.bytes(500, 10) }
            val after = opens
            assertThrows(IOException::class.java) { r.bytes(700, 10) }
            assertEquals(after, opens)
        }
    }

    @Test
    fun readAfterCloseFails() {
        val r = reader()
        r.close()
        assertThrows(IOException::class.java) { r.bytes(0, 10) }
    }
}
