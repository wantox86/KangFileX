package com.wantox86.kangfilex.domain.open

import android.content.ActivityNotFoundException
import com.wantox86.kangfilex.domain.model.VfsFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OpenFileLogicTest {

    @get:Rule val tmp = TemporaryFolder()

    private val table = mapOf("mp4" to "video/mp4", "pdf" to "application/pdf", "jpg" to "image/jpeg")
    private val lookup: (String) -> String? = { table[it] }

    @Test fun extensionIsLowercaseAndEdgeCasesAreEmpty() {
        assertEquals("pdf", MimeResolver.extensionOf("Laporan.PDF"))
        assertEquals("gz", MimeResolver.extensionOf("a.tar.gz"))
        assertEquals("", MimeResolver.extensionOf(".bashrc"))
        assertEquals("", MimeResolver.extensionOf("nama."))
        assertEquals("", MimeResolver.extensionOf("README"))
    }

    @Test fun mimeResolvedFromExtensionCaseInsensitive() {
        assertEquals("video/mp4", MimeResolver.resolve("Film.MP4", lookup))
        assertEquals("application/pdf", MimeResolver.resolve("a.pdf", lookup))
    }

    @Test fun unknownOrMissingExtensionFallsBackToOctetStream() {
        assertEquals(MimeResolver.FALLBACK, MimeResolver.resolve("a.xyz123", lookup))
        assertEquals(MimeResolver.FALLBACK, MimeResolver.resolve("README", lookup))
        assertEquals(MimeResolver.FALLBACK, MimeResolver.resolve("a.mp4", { "garbage" }))
        assertEquals(MimeResolver.FALLBACK, MimeResolver.resolve("a.mp4", { throw IllegalStateException("x") }))
    }

    @Test fun activityNotFoundMapsToNoApp() {
        val r = OpenLaunchGuard.tryLaunch { throw ActivityNotFoundException("none") }
        assertEquals(OpenLaunchResult.NO_APP, r)
    }

    @Test fun successAndOtherFailuresAreDistinguished() {
        var started = false
        assertEquals(OpenLaunchResult.LAUNCHED, OpenLaunchGuard.tryLaunch { started = true })
        assertTrue(started)
        assertEquals(OpenLaunchResult.FAILED, OpenLaunchGuard.tryLaunch { throw SecurityException() })
        assertEquals(OpenLaunchResult.FAILED, OpenLaunchGuard.tryLaunch { throw IllegalArgumentException() })
    }

    private fun file(path: String, provider: String, size: Long = 10L) =
        VfsFile(path.substringAfterLast('/'), path, false, size, 0L, provider)

    @Test fun localUnderPrimaryRootOpensDirectly() {
        val root = tmp.newFolder("storage").path
        val p = OpenPlanner.plan(file("$root/DCIM/a.jpg", "local"), "local", root)
        assertEquals(OpenPlan.DirectLocal, p)
    }

    @Test fun siblingPrefixAndTraversalAreNotUnderRoot() {
        val root = tmp.newFolder("storage").path
        assertFalse(OpenPlanner.isUnder("${root}2/a.jpg", root))
        assertFalse(OpenPlanner.isUnder("$root/../other/a.jpg", root))
        assertTrue(OpenPlanner.isUnder("$root/x/y.txt", root))
    }

    @Test fun localOutsideRootOrNoRootIsCopiedNotDirect() {
        val root = tmp.newFolder("storage").path
        assertEquals(OpenPlan.CopyToCache(false), OpenPlanner.plan(file("/mnt/sdcard2/a.mp4", "local"), "local", root))
        assertEquals(OpenPlan.CopyToCache(false), OpenPlanner.plan(file("$root/a.mp4", "local"), "local", null))
    }

    @Test fun remoteIsCopiedAndLargeNeedsConfirm() {
        val root = tmp.newFolder("storage").path
        val small = OpenPlanner.plan(file("/share/a.mp4", "smb1", 1024L), "local", root)
        val exactly = OpenPlanner.plan(file("/share/a.mp4", "smb1", OpenPlanner.LARGE_FILE_BYTES), "local", root)
        val big = OpenPlanner.plan(file("/share/a.mp4", "smb1", OpenPlanner.LARGE_FILE_BYTES + 1), "local", root)
        assertEquals(OpenPlan.CopyToCache(false), small)
        assertEquals(OpenPlan.CopyToCache(false), exactly)
        assertEquals(OpenPlan.CopyToCache(true), big)
    }

    @Test fun symlinkSizeUnknownDoesNotForceConfirm() {
        val root = tmp.newFolder("storage").path
        assertEquals(OpenPlan.CopyToCache(false), OpenPlanner.plan(file("/s/a", "sftp1", -1L), "local", root))
    }

    @Test fun cacheTargetsAreUniqueAndNameIsSanitized() {
        val cache = OpenCache(tmp.newFolder("open"))
        val a = cache.newTarget("../../evil/x.pdf")
        val b = cache.newTarget("x.pdf")
        assertTrue(a.parentFile!!.isDirectory)
        assertFalse(a.parentFile == b.parentFile)
        assertEquals(".._.._evil_x.pdf", a.name)
        assertEquals("file", OpenCache.safeName(".."))
        assertEquals("file", OpenCache.safeName("  "))
    }

    @Test fun purgeRemovesOnlyStaleFoldersAndDiscardRemovesOwnFolder() {
        val root = tmp.newFolder("open")
        var now = 1_000_000_000L
        val cache = OpenCache(root, ttlMillis = 1000L, clock = { now })
        val old = cache.newTarget("old.txt").also { it.writeText("x") }
        val fresh = cache.newTarget("fresh.txt").also { it.writeText("y") }
        old.parentFile!!.setLastModified(now - 5000L)
        fresh.parentFile!!.setLastModified(now)
        assertEquals(1, cache.purgeStale())
        assertFalse(old.parentFile!!.exists())
        assertTrue(fresh.exists())
        cache.discard(fresh)
        assertFalse(fresh.parentFile!!.exists())
        // discard tidak boleh menghapus folder di luar root cache
        val outside = tmp.newFolder("elsewhere").resolve("keep.txt").also { it.writeText("k") }
        cache.discard(outside)
        assertTrue(outside.exists())
        assertNull(File(root, "nonexistent").listFiles())
    }

    @Test fun safeNameStripsControlCharsAndKeepsShortNames() {
        assertEquals("a_b_c.txt", OpenCache.safeName("a\nb\rc.txt"))
        assertEquals("a_b.txt", OpenCache.safeName("a\u0000b.txt"))
        assertEquals("laporan.pdf", OpenCache.safeName("laporan.pdf"))
    }

    @Test fun safeNameLimitsUtf8BytesAndKeepsExtension() {
        for (unit in listOf("\u4e2d", "\uD83D\uDE00", "a")) {
            val name = unit.repeat(300) + ".mp4"
            val r = OpenCache.safeName(name)
            assertTrue("byte=${r.toByteArray().size}", r.toByteArray(Charsets.UTF_8).size <= OpenCache.MAX_NAME_BYTES)
            assertTrue(r, r.endsWith(".mp4"))
            assertTrue(r.length > 4)
            // tidak ada surrogate terpotong
            assertEquals(r, String(r.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        }
        val absurdExt = OpenCache.safeName("x." + "e".repeat(400))
        assertTrue(absurdExt.toByteArray().size <= OpenCache.MAX_NAME_BYTES)
    }

    @Test fun touchedFolderSurvivesPurgeUntilTtlAfterLastUse() {
        var now = System.currentTimeMillis()
        val root = tmp.newFolder("open")
        val cache = OpenCache(root, ttlMillis = 1000L, clock = { now })
        val used = cache.newTarget("used.pdf").apply { writeText("x") }
        val idle = cache.newTarget("idle.pdf").apply { writeText("x") }
        now += 5_000
        cache.touch(used)
        assertEquals(1, cache.purgeStale())
        assertTrue(used.exists())
        assertFalse(idle.exists())
        now += 5_000
        assertEquals(1, cache.purgeStale())
        assertFalse(used.exists())
    }

    @Test fun touchIgnoresFilesOutsideCacheRoot() {
        val root = tmp.newFolder("open")
        val outside = tmp.newFolder("outside")
        outside.setLastModified(1_000_000L)
        OpenCache(root, clock = { 9_000_000L }).touch(java.io.File(outside, "a.txt"))
        assertEquals(1_000_000L, outside.lastModified())
    }

    @Test fun cachedFileForOnlyMatchesOpenCacheUris() {
        val root = tmp.newFolder("open")
        assertEquals(
            java.io.File(java.io.File(root, "id"), "a.pdf"),
            OpenCache.cachedFileFor(root, listOf("open_cache", "id", "a.pdf"))
        )
        assertNull(OpenCache.cachedFileFor(root, listOf("primary_storage", "id", "a.pdf")))
        assertNull(OpenCache.cachedFileFor(root, listOf("open_cache", "..", "a.pdf")))
        assertNull(OpenCache.cachedFileFor(root, listOf("open_cache", "a.pdf")))
    }

    @Test fun safeNameReplacesLoneSurrogatesButKeepsPairs() {
        assertEquals("a_b_.txt", OpenCache.safeName("a\uD800b\uDC00.txt"))
        assertEquals("\uD83D\uDE00.txt", OpenCache.safeName("\uD83D\uDE00.txt"))
        val long = OpenCache.safeName("\uD800".repeat(300))
        assertTrue(long.toByteArray(Charsets.UTF_8).size <= OpenCache.MAX_NAME_BYTES)
        assertTrue(long.all { it == '_' })
    }
}
