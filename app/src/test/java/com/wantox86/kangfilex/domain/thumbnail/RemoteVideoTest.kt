package com.wantox86.kangfilex.domain.thumbnail

import kotlinx.coroutines.CoroutineStart

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private class BytesFile(private val data: ByteArray, private val chunk: Int = Int.MAX_VALUE) : RemoteFile {
    var calls = 0
    var error: Exception? = null
    override fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        calls++
        error?.let { throw it }
        if (fileOffset >= data.size) return -1
        val count = minOf(length, chunk, data.size - fileOffset.toInt())
        System.arraycopy(data, fileOffset.toInt(), buffer, offset, count)
        return count
    }

    override fun close() = Unit
}

private val DATA = ByteArray(1000) { (it % 251).toByte() }

class RemoteMediaReaderTest {
    private var time = 0L

    private fun reader(
        file: RemoteFile,
        size: Long = DATA.size.toLong(),
        cachedBlocks: Int = 8,
        maxBytes: Long = 10_000
    ) = RemoteMediaReader(file, size, 100, cachedBlocks, maxBytes, 1_000, { time })

    private fun RemoteMediaReader.bytes(position: Long, length: Int): ByteArray? {
        val out = ByteArray(length + 2)
        val count = readAt(position, out, 2, length)
        return if (count < 0) null else out.copyOfRange(2, 2 + count)
    }

    @Test
    fun `offset sembarang lintas blok, meski server memberi potongan pendek`() {
        val reader = reader(BytesFile(DATA, chunk = 7))
        assertArrayEquals(DATA.copyOfRange(95, 405), reader.bytes(95, 310))
        assertArrayEquals(DATA.copyOfRange(0, 1), reader.bytes(0, 1))
    }

    @Test
    fun `EOF dan permintaan kosong`() {
        val reader = reader(BytesFile(DATA))
        assertArrayEquals(DATA.copyOfRange(990, 1000), reader.bytes(990, 50))
        assertNull(reader.bytes(1000, 1))
        assertNull(reader.bytes(5000, 1))
        assertNull(reader.bytes(-1, 1))
        assertEquals(0, reader.readAt(10, ByteArray(1), 0, 0))
    }

    @Test
    fun `berkas lebih pendek dari listing`() {
        val reader = reader(BytesFile(DATA.copyOf(150)))
        assertArrayEquals(DATA.copyOfRange(100, 150), reader.bytes(100, 100))
        assertNull(reader.bytes(150, 10))
        assertNull(reader.bytes(500, 10))
    }

    @Test
    fun `blok di cache tidak diunduh ulang, cache dibatasi`() {
        val file = BytesFile(DATA)
        val reader = reader(file, cachedBlocks = 2)
        reader.bytes(0, 10)
        reader.bytes(50, 10)
        assertEquals(1, file.calls)
        reader.bytes(100, 1)
        reader.bytes(200, 1)
        reader.bytes(0, 1)
        assertEquals(4, file.calls)
        assertEquals(400, reader.bytesFetched)
    }

    @Test
    fun `jendela awal dan ekor, di luar itu tidak menyentuh server`() {
        val file = BytesFile(DATA)
        val reader = RemoteMediaReader(file, 1000, 100, 8, 10_000, 1_000, { time }, headLimit = 300, tailBytes = 200)
        assertArrayEquals(DATA.copyOfRange(250, 300), reader.bytes(250, 100))
        val calls = file.calls
        assertNull(reader.bytes(300, 10))
        assertNull(reader.bytes(799, 10))
        assertEquals(calls, file.calls)
        assertArrayEquals(DATA.copyOfRange(800, 1000), reader.bytes(800, 500))
        assertNull(reader.failure)
        assertEquals(Long.MAX_VALUE, RemoteVideoLimits.headLimit("a.mp4"))
        assertEquals(RemoteVideoLimits.MATROSKA_HEAD_BYTES, RemoteVideoLimits.headLimit("/x/a.MKV"))
    }

    @Test
    fun `batas total byte menghentikan pembacaan`() {
        val file = BytesFile(DATA)
        val reader = reader(file, maxBytes = 250)
        assertEquals(200, reader.bytes(0, 200)!!.size)
        assertNull(reader.bytes(200, 10))
        // Setelah terlampaui, cache pun tidak dilayani dan server tidak disentuh lagi.
        assertNull(reader.bytes(0, 10))
        assertEquals(2, file.calls)
        assertEquals(200, reader.bytesFetched)
        assertNull(reader.failure)
    }

    @Test
    fun `batal dan batas waktu tidak menyentuh server lagi`() {
        val file = BytesFile(DATA)
        val aborted = reader(file)
        aborted.abort()
        assertNull(aborted.bytes(0, 10))
        val late = reader(file)
        time = 1_000
        assertNull(late.bytes(0, 10))
        assertEquals(0, file.calls)
    }

    @Test
    fun `batal di tengah blok`() {
        lateinit var reader: RemoteMediaReader
        var calls = 0
        reader = reader(object : RemoteFile {
            override fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                calls++
                reader.abort()
                return 10
            }

            override fun close() = Unit
        })
        assertNull(reader.bytes(0, 100))
        assertEquals(1, calls)
    }

    @Test
    fun `error server disimpan untuk diteruskan`() {
        val file = BytesFile(DATA)
        val error = IOException("putus")
        file.error = error
        val reader = reader(file)
        assertNull(reader.bytes(0, 10))
        assertSame(error, reader.failure)
        assertNull(reader.bytes(0, 10))
        assertEquals(1, file.calls)
    }

    @Test
    fun `dimensi frame ekstrem tidak didekode`() {
        assertTrue(RemoteVideoLimits.canDecodeFrame(3840, 2160))
        assertTrue(RemoteVideoLimits.canDecodeFrame(2160, 3840))
        assertFalse(RemoteVideoLimits.canDecodeFrame(7680, 4320))
        assertFalse(RemoteVideoLimits.canDecodeFrame(8000, 16))
        assertFalse(RemoteVideoLimits.canDecodeFrame(4096, 4096))
        assertFalse(RemoteVideoLimits.canDecodeFrame(0, 100))
    }
}

class AbandonableCallsTest {
    @Test
    fun `hasil dan exception diteruskan`() = runBlocking {
        val calls = AbandonableCalls(1)
        assertEquals("a", calls.run(5_000, {}) { "a" })
        Thread.sleep(50)
        val thrown = runCatching { calls.run<String>(5_000, {}) { throw IOException("x") } }
        assertTrue(thrown.exceptionOrNull() is IOException)
    }

    @Test
    fun `panggilan menggantung ditinggalkan dan jumlahnya dibatasi`() = runBlocking {
        val calls = AbandonableCalls(1)
        val release = CountDownLatch(1)
        var aborted = false
        assertNull(calls.run(50, { aborted = true }) { release.await() })
        assertTrue(aborted)
        assertThrows(ThumbnailTransientException::class.java) { runBlocking { calls.run(50, {}) { } } }
        release.countDown()
        Thread.sleep(100)
        assertEquals(1, calls.run(5_000, {}) { 1 })
    }

    @Test
    fun `pembatalan memanggil abort`() = runBlocking {
        val calls = AbandonableCalls(1)
        val aborted = CountDownLatch(1)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            calls.run(60_000, { aborted.countDown() }) { aborted.await(10, TimeUnit.SECONDS) }
        }
        yield()
        job.cancelAndJoin()
        assertEquals(0, aborted.count)
    }
}

class VideoRetryTest {
    private var time = 0L
    private val file = BytesFile(DATA)
    private fun reader(maxBytes: Long = 10_000) =
        RemoteMediaReader(file, DATA.size.toLong(), 100, 8, maxBytes, 1_000, { time })

    private val key = ThumbnailKey("/v.mp4", 1L, 1L, "smb")

    /** Meniru retriever: baca, lalu kembalikan null bila bacaan ditolak. */
    private fun RemoteMediaReader.frame(position: Long = 0): String? =
        if (readAt(position, ByteArray(10), 0, 10) < 0) null else "frame"

    private fun decode(reader: RemoteMediaReader, block: () -> String?): Result<String?> = runBlocking {
        runCatching { AbandonableCalls(1).decodeVideo(reader, 5_000, block) }
    }

    @Test
    fun `decode normal dan codec tidak mampu diteruskan apa adanya`() {
        reader().let { assertEquals("frame", decode(it) { it.frame() }.getOrThrow()) }
        assertNull(decode(reader()) { null }.getOrThrow())
        val broken = decode(reader()) { error("rusak") }.exceptionOrNull()
        assertTrue(broken is IllegalStateException)
    }

    @Test
    fun `batas waktu di tengah decode bukan sukses tanpa gambar maupun gagal permanen`() {
        // Retriever tetap mengembalikan resolusi tanpa frame, atau melempar.
        listOf<() -> String>({ "ikon" }, { error("setDataSource gagal") }).forEach { after ->
            val reader = reader()
            val result = decode(reader) {
                time += 1_000
                reader.frame()
                after()
            }
            assertTrue(result.exceptionOrNull() is VideoTimeoutException)
        }
    }

    @Test
    fun `retriever menggantung dihitung habis waktu`() = runBlocking {
        val release = CountDownLatch(1)
        val result = runCatching {
            AbandonableCalls(1).decodeVideo(reader(), 50) { release.await(); "telat" }
        }
        release.countDown()
        assertTrue(result.exceptionOrNull() is VideoTimeoutException)
    }

    @Test
    fun `batas byte tetap sifat berkas`() {
        val reader = reader(maxBytes = 50)
        // Retriever terus membaca setelah ditolak; tetap bukan "habis waktu".
        assertNull(decode(reader) { reader.frame() ?: reader.frame() }.getOrThrow())
        assertFalse(reader.interrupted)
    }

    @Test
    fun `habis waktu dicoba lagi setelah jeda, paling banyak tiga kali`() {
        val retries = TimeoutRetries(maxAttempts = 3, backoffMs = 100, now = { time })
        assertTrue(retries.allow(key))
        assertTrue(retries.timedOut(key))
        assertThrows(ThumbnailTransientException::class.java) { retries.allow(key) }
        time += 100
        assertTrue(retries.allow(key))
        assertTrue(retries.timedOut(key))
        time += 199
        assertThrows(ThumbnailTransientException::class.java) { retries.allow(key) }
        time += 1
        assertTrue(retries.allow(key))
        assertFalse(retries.timedOut(key))
        time += 1_000_000
        assertFalse(retries.allow(key))
        assertTrue(retries.allow(key.copy(size = 2)))
    }

    @Test
    fun `sukses menghapus hitungan`() {
        val retries = TimeoutRetries(maxAttempts = 2, backoffMs = 100, now = { time })
        retries.timedOut(key)
        retries.succeeded(key)
        assertTrue(retries.allow(key))
        assertTrue(retries.timedOut(key))
    }
}
