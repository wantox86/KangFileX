package com.wantox86.kangfilex.data.local

import com.wantox86.kangfilex.domain.vfs.RecursionDepthExceededException
import com.wantox86.kangfilex.domain.vfs.RecursionLimits
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

class LocalVfsProviderSymlinkTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun TestScope.provider() = LocalVfsProvider(ioDispatcher = StandardTestDispatcher(testScheduler))

    private fun link(link: File, target: String) {
        try {
            Files.createSymbolicLink(link.toPath(), Paths.get(target))
        } catch (_: UnsupportedOperationException) {
            Assume.assumeTrue("FS tanpa symlink", false)
        }
    }

    @Test
    fun listFilesFlagsSymlinksAccuratelyIncludingDanglingAndSelfLoop() = runTest {
        val root = tmp.newFolder("r")
        File(root, "dir").mkdirs()
        File(root, "file.txt").writeText("x")
        link(File(root, "toDir"), File(root, "dir").absolutePath)
        link(File(root, "toFile"), File(root, "file.txt").absolutePath)
        link(File(root, "dangling"), "/nonexistent-kf30")
        link(File(root, "a"), "a") // loop a -> a

        val byName = provider().listFiles(root.absolutePath).getOrThrow().associateBy { it.name }

        assertFalse(byName.getValue("dir").isSymlink)
        assertFalse(byName.getValue("file.txt").isSymlink)
        assertTrue(byName.getValue("toDir").isSymlink)
        assertTrue(byName.getValue("toDir").isDirectory)
        assertTrue(byName.getValue("toFile").isSymlink)
        assertFalse(byName.getValue("toFile").isDirectory)
        assertTrue(byName.getValue("dangling").isSymlink)
        assertTrue("loop a->a tetap terdaftar & ditandai symlink", byName.getValue("a").isSymlink)
        assertFalse(byName.getValue("a").isDirectory)
    }

    @Test
    fun deleteRecursiveRemovesLinksButNeverTargetContents() = runTest {
        val base = tmp.newFolder("b")
        val victim = File(base, "victim").apply { mkdirs() }
        val keep = File(base, "keep").apply { mkdirs() }
        File(keep, "precious.txt").writeText("KEEP")
        link(File(victim, "up"), "..")
        link(File(victim, "keepLink"), keep.absolutePath)
        File(victim, "x.txt").writeText("x")

        assertTrue(provider().delete(victim.absolutePath, recursive = true).isSuccess)

        assertFalse(victim.exists())
        assertEquals("KEEP", File(keep, "precious.txt").readText())
        assertTrue(base.exists())
    }

    @Test
    fun recursiveDeleteHasDepthGuard() = runTest {
        val root = tmp.newFolder("deep")
        File(root, "keep.txt").writeText("k")
        File(root, "side").apply { mkdirs() }.let { File(it, "s.txt").writeText("s") }
        var cur = root
        repeat(RecursionLimits.MAX_DEPTH + 6) { cur = File(cur, "d").apply { mkdirs() } }

        val r = provider().delete(root.absolutePath, recursive = true)

        assertTrue(r.exceptionOrNull() is RecursionDepthExceededException)
        assertTrue("tak menghapus apa pun di atas batas", root.exists())
        // pre-check kedalaman: gagal SEBELUM ada yang terhapus (bukan state parsial)
        assertTrue(File(root, "keep.txt").exists() && File(root, "side/s.txt").exists())
    }

    @Test
    fun moderatelyDeepTreeStillDeletes() = runTest {
        val root = tmp.newFolder("ok")
        var cur = root
        repeat(RecursionLimits.MAX_DEPTH - 4) { cur = File(cur, "d").apply { mkdirs() } }
        assertTrue(provider().delete(root.absolutePath, recursive = true).isSuccess)
        assertFalse(root.exists())
    }

    @Test
    fun canonicalPathResolvesSymlinksAndCountChildrenSkipsLinks() = runTest {
        val base = tmp.newFolder("c")
        val real = File(base, "real").apply { mkdirs() }
        File(real, "f").writeText("1")
        File(real, "g").mkdirs()
        val l = File(base, "l")
        link(l, real.absolutePath)
        val p = provider()

        assertEquals(real.canonicalPath, p.canonicalPath(l.absolutePath))
        assertEquals(1 to 1, p.countChildren(real.absolutePath))
        assertNull("symlink tidak dihitung/ditelusuri", p.countChildren(l.absolutePath))
        assertNull(p.countChildren(File(base, "nope").absolutePath))
    }
}
