package com.wantox86.kangfilex.data.ftp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class FtpStreamsTest {

    @Test
    fun inputStreamCloseCallsCompletePendingCommandOnceAndClosesOwnedConnection() {
        val events = mutableListOf<String>()
        val connection = RecordingFtpConnection(events = events, completeResult = true)
        val raw = object : InputStream() {
            private val backing = ByteArrayInputStream("halo".toByteArray())
            override fun read(): Int = backing.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = backing.read(b, off, len)
            override fun close() {
                events.add("delegate.close")
                backing.close()
            }
        }

        val stream = FtpInputStream(raw, connection, ownsConnection = true)
        assertArrayEquals("halo".toByteArray(), stream.readBytes())
        stream.close()
        // Idempotent: pemanggilan kedua tidak boleh memanggil ulang
        stream.close()

        assertEquals(
            listOf("delegate.close", "completePendingCommand", "connection.close"),
            events
        )
        assertEquals(1, connection.completeCount)
        assertEquals(1, connection.closeCount)
    }

    @Test
    fun inputStreamCloseDoesNotCloseUnownedConnection() {
        val events = mutableListOf<String>()
        val connection = RecordingFtpConnection(events = events, completeResult = true)
        val stream = FtpInputStream(ByteArrayInputStream(byteArrayOf(1, 2)), connection, ownsConnection = false)

        stream.readBytes()
        stream.close()

        assertEquals(listOf("completePendingCommand"), events)
        assertEquals(0, connection.closeCount)
    }

    @Test
    fun inputStreamClosedEarlyWithFalseCompleteDoesNotThrow() {
        val events = mutableListOf<String>()
        val connection = RecordingFtpConnection(events = events, completeResult = false)
        val stream = FtpInputStream(
            ByteArrayInputStream("konten panjang untuk dibatalkan".toByteArray()),
            connection,
            ownsConnection = true
        )

        // Baca hanya 1 byte lalu tutup sebelum EOF
        assertEquals('k'.code, stream.read())
        stream.close()

        assertEquals(1, connection.completeCount)
        assertEquals(1, connection.closeCount)
    }

    @Test
    fun inputStreamAtEofWithFalseCompleteThrowsIOException() {
        val events = mutableListOf<String>()
        val connection = RecordingFtpConnection(events = events, completeResult = false)
        val stream = FtpInputStream(
            ByteArrayInputStream("abc".toByteArray()),
            connection,
            ownsConnection = true
        )

        assertArrayEquals("abc".toByteArray(), stream.readBytes())
        var thrown: IOException? = null
        try {
            stream.close()
        } catch (e: IOException) {
            thrown = e
        }
        assertTrue(thrown != null)
        assertEquals(1, connection.completeCount)
        assertEquals(1, connection.closeCount)
    }

    @Test
    fun delegateCloseFailureStillCallsCompletePendingCommandAndClosesConnection() {
        val events = mutableListOf<String>()
        val connection = RecordingFtpConnection(events = events, completeResult = true)
        val failingRaw = object : InputStream() {
            override fun read(): Int = -1
            override fun close() {
                events.add("delegate.close")
                throw IOException("gagal tutup socket data")
            }
        }

        val stream = FtpInputStream(failingRaw, connection, ownsConnection = true)
        var thrown: IOException? = null
        try {
            stream.close()
        } catch (e: IOException) {
            thrown = e
        }

        assertEquals("gagal tutup socket data", thrown?.message)
        assertEquals(
            listOf("delegate.close", "completePendingCommand", "connection.close"),
            events
        )
    }

    @Test
    fun outputStreamFlushesWritesDataAndThrowsWhenCompleteReturnsFalse() {
        val events = mutableListOf<String>()
        val buffer = ByteArrayOutputStream()
        val delegate = object : OutputStream() {
            override fun write(b: Int) {
                buffer.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                buffer.write(b, off, len)
            }

            override fun flush() {
                events.add("delegate.flush")
                buffer.flush()
            }

            override fun close() {
                events.add("delegate.close")
                buffer.close()
            }
        }

        val connectionOk = RecordingFtpConnection(events = events, completeResult = true)
        val outOk = FtpOutputStream(delegate, connectionOk, ownsConnection = true)
        outOk.write("data-upload".toByteArray())
        outOk.close()
        outOk.close()

        assertArrayEquals("data-upload".toByteArray(), buffer.toByteArray())
        assertEquals(
            listOf("delegate.flush", "delegate.close", "completePendingCommand", "connection.close"),
            events
        )

        val failEvents = mutableListOf<String>()
        val connectionFail = RecordingFtpConnection(events = failEvents, completeResult = false)
        val outFail = FtpOutputStream(ByteArrayOutputStream(), connectionFail, ownsConnection = true)
        outFail.write("x".toByteArray())

        var thrown: IOException? = null
        try {
            outFail.close()
        } catch (e: IOException) {
            thrown = e
        }
        assertEquals("Upload FTP gagal diselesaikan server", thrown?.message)
        assertEquals(1, connectionFail.completeCount)
        assertEquals(1, connectionFail.closeCount)
    }

    @Test
    fun outputStreamWriteByteArrayDelegatesBulkWithoutByteByByte() {
        var singleByteWriteCount = 0
        var bulkWriteCount = 0
        val written = ByteArrayOutputStream()
        val spyDelegate = object : OutputStream() {
            override fun write(b: Int) {
                singleByteWriteCount++
                written.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                bulkWriteCount++
                written.write(b, off, len)
            }
        }

        val connection = RecordingFtpConnection(mutableListOf(), completeResult = true)
        val payload = "0123456789abcdef".toByteArray()
        FtpOutputStream(spyDelegate, connection, ownsConnection = true).use { out ->
            out.write(payload, 2, 8)
        }

        assertEquals(0, singleByteWriteCount)
        assertEquals(1, bulkWriteCount)
        assertArrayEquals("23456789".toByteArray(), written.toByteArray())
    }

    private class RecordingFtpConnection(
        private val events: MutableList<String>,
        private val completeResult: Boolean
    ) : FtpConnection {
        var completeCount: Int = 0
            private set
        var closeCount: Int = 0
            private set

        override fun isAlive(): Boolean = true
        override fun list(path: String): List<FtpEntry> = emptyList()
        override fun exists(path: String): Boolean = false
        override fun mkdir(path: String) {}
        override fun deleteFile(path: String) {}
        override fun removeDir(path: String) {}
        override fun rename(oldPath: String, newPath: String) {}
        override fun retrieveStream(path: String): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun storeStream(path: String, overwrite: Boolean): OutputStream = ByteArrayOutputStream()

        override fun completePendingCommand(): Boolean {
            completeCount++
            events.add("completePendingCommand")
            return completeResult
        }

        override fun close() {
            closeCount++
            events.add("connection.close")
        }
    }
}
