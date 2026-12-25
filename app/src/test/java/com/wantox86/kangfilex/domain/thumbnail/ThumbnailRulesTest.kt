package com.wantox86.kangfilex.domain.thumbnail

import com.wantox86.kangfilex.domain.model.VfsFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThumbnailRulesTest {

    private fun file(name: String, size: Long = 10L, mtime: Long = 1L, provider: String = "local", dir: Boolean = false) =
        VfsFile(name, "/s/$name", dir, size, mtime, provider)

    @Test
    fun `jenis media dari ekstensi, tanpa peduli kapital`() {
        listOf("a.jpg", "a.JPEG", "a.png", "a.webp", "a.gif", "a.HEIC", "a.heif")
            .forEach { assertEquals(it, MediaKind.IMAGE, ThumbnailRules.mediaKind(it)) }
        listOf("a.mp4", "a.MKV", "a.webm", "a.3gp", "a.mov")
            .forEach { assertEquals(it, MediaKind.VIDEO, ThumbnailRules.mediaKind(it)) }
        listOf("a.txt", "jpg", "a.jpg.zip", "a.", "").forEach { assertNull(it, ThumbnailRules.mediaKind(it)) }
    }

    @Test
    fun `hanya berkas media lokal dengan ukuran diketahui`() {
        assertEquals(
            ThumbnailRequest(ThumbnailKey("/s/a.jpg", 10L, 1L), MediaKind.IMAGE),
            ThumbnailRules.requestFor(file("a.jpg"), "local")
        )
        listOf("sftp-1", "smb-1", "ftp-1").forEach {
            assertNull(ThumbnailRules.requestFor(file("a.jpg", provider = it), "local"))
        }
        assertNull(ThumbnailRules.requestFor(file("a.jpg", dir = true), "local"))
        assertNull(ThumbnailRules.requestFor(file("a.jpg", size = -1L), "local"))
    }

    @Test
    fun `kunci cache berubah bila ukuran atau mtime berubah`() {
        val key = ThumbnailRules.requestFor(file("a.jpg"), "local")!!.key
        assertNotEquals(key, ThumbnailRules.requestFor(file("a.jpg", size = 11L), "local")!!.key)
        assertNotEquals(key, ThumbnailRules.requestFor(file("a.jpg", mtime = 2L), "local")!!.key)
        assertEquals(key, ThumbnailRules.requestFor(file("a.jpg"), "local")!!.key)
    }

    @Test
    fun `format resolusi`() {
        assertEquals("4624x2604", ThumbnailRules.formatResolution(4624, 2604))
        assertEquals("", ThumbnailRules.formatResolution(0, 100))
        assertEquals("", ThumbnailRules.formatResolution(100, -1))
    }

    @Test
    fun `fitWithin menjaga rasio dan tidak memperbesar`() {
        assertEquals(147 to 83, ThumbnailRules.fitWithin(4624, 2604, 147, 115))
        assertEquals(65 to 115, ThumbnailRules.fitWithin(2604, 4624, 147, 115))
        assertEquals(10 to 10, ThumbnailRules.fitWithin(10, 10, 147, 115))
        assertEquals(147 to 1, ThumbnailRules.fitWithin(100_000, 1, 147, 115))
    }
}
