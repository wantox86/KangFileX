package com.wantox86.kangfilex.domain.thumbnail

import com.wantox86.kangfilex.domain.model.VfsFile
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.EOFException
import kotlin.random.Random

private class MemoryFile(private val data: ByteArray) : RemoteFile {
    var bytesRead = 0
    var calls = 0
    override fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        calls++
        if (fileOffset >= data.size) return -1
        val count = minOf(length, data.size - fileOffset.toInt())
        System.arraycopy(data, fileOffset.toInt(), buffer, offset, count)
        bytesRead += count
        return count
    }

    override fun close() = Unit
}

private val THUMB = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())

private fun ByteArrayOutputStream.le16(v: Int) = apply { write(v); write(v shr 8) }
private fun ByteArrayOutputStream.le32(v: Long) = apply { le16(v.toInt()); le16((v shr 16).toInt()) }
private fun ByteArrayOutputStream.entry(tag: Int, type: Int, value: Long) =
    le16(tag).le16(type).le32(1).le32(value)

private fun tiff(
    orientation: Int = 6,
    ifd0: Long = 8,
    nextIfd: Long = 26,
    offset: Long = 68,
    length: Long = THUMB.size.toLong(),
    count: Int = 3
): ByteArray {
    val out = ByteArrayOutputStream()
    out.write("II".toByteArray()); out.le16(42).le32(ifd0)
    out.le16(1).entry(0x0112, 3, orientation.toLong()).le32(nextIfd)
    out.le16(count).entry(0x0103, 3, 6).entry(0x0201, 4, offset).entry(0x0202, 4, length).le32(0)
    out.write(THUMB)
    return out.toByteArray()
}

private fun segment(marker: Int, payload: ByteArray) = ByteArrayOutputStream().apply {
    write(0xFF); write(marker); write((payload.size + 2) shr 8); write(payload.size + 2); write(payload)
}.toByteArray()

private fun jpeg(tiff: ByteArray?, padding: Int = 0, body: Int = 200_000): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(0xFF); out.write(0xD8)
    if (tiff != null) out.write(segment(0xE1, "Exif\u0000\u0000".toByteArray() + tiff))
    repeat(padding) { out.write(segment(0xE2, ByteArray(60_000))) }
    out.write(segment(0xC0, byteArrayOf(8, 0x0B, 0xB8.toByte(), 0x0F, 0xA0.toByte(), 3, 1, 0x22, 0, 2, 0x11, 1, 3, 0x11, 1)))
    out.write(segment(0xDA, byteArrayOf(3, 1, 0, 2, 0x11, 3, 0x11, 0, 0x3F, 0)))
    out.write(ByteArray(body))
    return out.toByteArray()
}

private fun parse(data: ByteArray, file: MemoryFile = MemoryFile(data)) =
    JpegExifParser.parse(RemoteBytes(file, data.size.toLong(), {}))

class JpegExifParserTest {

    @Test
    fun `thumbnail orientasi dan resolusi terbaca dari satu blok saja`() {
        val data = jpeg(tiff())
        val file = MemoryFile(data)
        val info = parse(data, file)!!
        assertArrayEquals(THUMB, info.thumbnail)
        assertEquals(6, info.orientation)
        assertEquals(3000, info.displayWidth)
        assertEquals(4000, info.displayHeight)
        assertEquals(32 * 1024, file.bytesRead)
    }

    @Test
    fun `segmen besar dilompati tanpa diunduh`() {
        val data = jpeg(tiff(orientation = 1), padding = 4)
        val file = MemoryFile(data)
        assertEquals(4000, parse(data, file)!!.width)
        assert(file.bytesRead < data.size / 2) { file.bytesRead }
    }

    @Test
    fun `bukan JPEG ditolak`() {
        assertNull(parse(ByteArray(100)))
        assertNull(parse(byteArrayOf(1)))
    }

    @Test
    fun `offset dan panjang jahat tidak menghasilkan thumbnail`() {
        val bad = listOf(
            tiff(offset = 0xFFFFFFFFL),
            tiff(length = 0xFFFFFFFFL),
            tiff(offset = 68, length = 100_000),
            tiff(offset = 2),
            tiff(length = 0),
            tiff(count = 0xFFFF),
            tiff(nextIfd = 0xFFFFFFF0L),
            tiff(nextIfd = 8),
            tiff(ifd0 = 0xFFFFFFFFL)
        )
        for (t in bad) assertNull(parse(jpeg(t))!!.thumbnail)
        assertNull(parse(jpeg(tiff(orientation = 99)))!!.orientation)
    }

    @Test
    fun `header terpotong tidak melempar`() {
        val data = jpeg(tiff(), body = 0)
        for (size in 4 until data.size) assertNotNull(parse(data.copyOf(size)))
    }

    @Test
    fun `byte acak dan bit yang dirusak tidak pernah melempar`() {
        val random = Random(43)
        val valid = jpeg(tiff(), body = 100)
        repeat(3000) {
            val data = valid.copyOf()
            repeat(1 + random.nextInt(8)) { data[2 + random.nextInt(data.size - 2)] = random.nextInt().toByte() }
            parse(data)
        }
        repeat(500) { parse(byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + random.nextBytes(random.nextInt(2, 500))) }
    }

    @Test
    fun `segmen tak berujung berhenti di batas header`() {
        val data = jpeg(null, padding = 40)
        val file = MemoryFile(data)
        assertEquals(0, parse(data, file)!!.width)
        assert(file.bytesRead < JpegExifParser.MAX_HEADER_BYTES) { file.bytesRead }
    }
}

class RemoteBytesTest {

    @Test
    fun `blok tidak diunduh dua kali`() {
        val data = Random(1).nextBytes(100_000)
        val file = MemoryFile(data)
        val bytes = RemoteBytes(file, data.size.toLong(), {})
        bytes.read(0, 10)
        assertArrayEquals(data, bytes.read(0, data.size))
        assertEquals(data.size, file.bytesRead)
    }

    @Test
    fun `batal menghentikan sebelum permintaan berikutnya`() {
        val file = MemoryFile(ByteArray(1_000_000))
        var allowed = 2
        val bytes = RemoteBytes(file, 1_000_000, { if (allowed-- <= 0) throw CancellationException() })
        assertThrows(CancellationException::class.java) { bytes.read(0, 1_000_000) }
        assertEquals(2, file.calls)
    }

    @Test
    fun `berkas lebih pendek dari listing dan permintaan di luar ukuran gagal`() {
        val bytes = RemoteBytes(MemoryFile(ByteArray(10)), 100, {})
        assertThrows(EOFException::class.java) { bytes.read(0, 100) }
        assertThrows(EOFException::class.java) { bytes.read(99, 2) }
        assertThrows(EOFException::class.java) { bytes.read(-1, 2) }
    }
}

class RemoteRequestRulesTest {
    private fun file(name: String, size: Long, symlink: Boolean = false) = VfsFile(
        name = name, path = "/$name", isDirectory = false, size = size, lastModified = 1,
        providerId = "s1", isSymlink = symlink
    )

    @Test
    fun `batas ukuran`() {
        val max = RemoteImageRules.MAX_FULL_DOWNLOAD_BYTES
        assertNotNull(ThumbnailRules.remoteRequestFor(file("a.png", max), "x"))
        assertNull(ThumbnailRules.remoteRequestFor(file("a.png", max + 1), "x"))
        assertNotNull(ThumbnailRules.remoteRequestFor(file("a.JPG", max * 10), "x"))
        assertNull(ThumbnailRules.remoteRequestFor(file("a.jpg", 0), "x"))
    }

    @Test
    fun `video diterima tanpa batas ukuran, symlink dan bukan media diabaikan, sumber masuk kunci`() {
        listOf("a.mp4", "a.MKV", "a.webm", "a.3gp", "a.mov").forEach {
            assertEquals(MediaKind.VIDEO, ThumbnailRules.remoteRequestFor(file(it, 5L shl 30), "x")!!.kind)
        }
        assertNull(ThumbnailRules.remoteRequestFor(file("a.mp4", 0), "x"))
        assertNull(ThumbnailRules.remoteRequestFor(file("a.mp4", 10, symlink = true), "x"))
        assertNull(ThumbnailRules.remoteRequestFor(file("a.txt", 10), "x"))
        assertNull(ThumbnailRules.remoteRequestFor(file("a.jpg", 10, symlink = true), "x"))
        assertEquals("x", ThumbnailRules.remoteRequestFor(file("a.jpg", 10), "x")!!.key.source)
    }
}
