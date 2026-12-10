package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.data.local.LocalVfsProvider
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files

/** KF-30: symlink tidak ditelusuri; loop/kedalaman patologis berhenti dengan galat jelas sebelum menulis apa pun. */
class TransferEngineSymlinkLoopTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun TestScope.local() = LocalVfsProvider(ioDispatcher = StandardTestDispatcher(testScheduler))
    private fun TestScope.engine(p: VfsProvider) =
        TransferEngine(p, ioDispatcher = StandardTestDispatcher(testScheduler))

    private fun link(link: File, target: String) {
        try {
            Files.createSymbolicLink(link.toPath(), java.nio.file.Paths.get(target))
        } catch (_: UnsupportedOperationException) {
            Assume.assumeTrue("FS tanpa symlink", false)
        }
    }

    private suspend fun vfs(p: LocalVfsProvider, f: File): VfsFile =
        p.listFiles(f.parentFile!!.absolutePath).getOrThrow().first { it.name == f.name }

    /** src/tree berisi: real.txt, sub/inner.txt, up -> .., self -> ., dangling -> /nonexistent, f -> ../secret.txt, d -> ../outside */
    private fun buildLoopyTree(): Triple<File, File, File> {
        val base = tmp.newFolder("base")
        val tree = File(base, "tree").apply { mkdirs() }
        File(tree, "real.txt").writeText("REAL")
        File(tree, "sub").mkdirs()
        File(tree, "sub/inner.txt").writeText("INNER")
        val secret = File(base, "secret.txt").apply { writeText("SECRET") }
        val outside = File(base, "outside").apply { mkdirs() }
        File(outside, "o.txt").writeText("OUT")
        link(File(tree, "up"), "..")
        link(File(tree, "self"), ".")
        link(File(tree, "sub/loop"), "../..")
        link(File(tree, "dangling"), "/nonexistent-kf30")
        link(File(tree, "f"), secret.absolutePath)
        link(File(tree, "d"), outside.absolutePath)
        return Triple(tree, secret, outside)
    }

    @Test
    fun copyTerminatesSkipsAllSymlinksAndCopiesOnlyRegularContent() = runTest {
        val p = local()
        val (tree, secret, outside) = buildLoopyTree()
        val dst = tmp.newFolder("dst")

        val result = engine(p).execute(
            TransferRequest("j", TransferOperation.COPY, listOf(vfs(p, tree)), dst.absolutePath)
        ) { ConflictDecision(ConflictAction.OVERWRITE) }

        assertEquals(2, result.filesTransferred)
        assertEquals("REAL", File(dst, "tree/real.txt").readText())
        assertEquals("INNER", File(dst, "tree/sub/inner.txt").readText())
        // 6 symlink: up, self, sub/loop, dangling, f, d
        assertEquals(6, result.symlinksSkipped)
        assertEquals("tidak dihitung ganda sebagai dilewati", 0, result.filesSkipped)
        assertTrue("tidak ada galat", result.errors.isEmpty())
        assertEquals(setOf("up", "self", "loop", "dangling", "f", "d"), result.skippedSymlinkNames.toSet())
        // isi di luar pohon tak ikut tersalin
        val copied = dst.walkTopDown().map { it.name }.toSet()
        assertFalse("SECRET bocor", copied.contains("secret.txt"))
        assertFalse(copied.contains("o.txt"))
        assertFalse(File(dst, "tree/up").exists() || Files.isSymbolicLink(File(dst, "tree/up").toPath()))
        assertEquals("SECRET", secret.readText())
        assertEquals(1, outside.listFiles()!!.size)
    }

    @Test
    fun moveKeepsSymlinksAndSourceFolderAndNeverTouchesTargets() = runTest {
        val p = local()
        val (tree, secret, outside) = buildLoopyTree()
        val dst = tmp.newFolder("dstMove")
        // paksa jalur copy+delete (bukan fast-path rename): tujuan sudah punya folder 'tree' -> merge
        File(dst, "tree").mkdirs()

        val result = engine(p).execute(
            TransferRequest("j", TransferOperation.MOVE, listOf(vfs(p, tree)), dst.absolutePath)
        ) { ConflictDecision(ConflictAction.OVERWRITE) }

        assertEquals(2, result.filesTransferred)
        assertEquals(6, result.symlinksSkipped)
        assertTrue(File(dst, "tree/real.txt").exists())
        assertFalse("file biasa pindah", File(tree, "real.txt").exists())
        // symlink + folder sumber dipertahankan, target tak tersentuh
        for (n in listOf("up", "self", "dangling", "f", "d")) {
            assertTrue("$n harus tetap ada", Files.isSymbolicLink(File(tree, n).toPath()))
        }
        assertTrue(tree.exists())
        assertEquals("SECRET", secret.readText())
        assertEquals("OUT", File(outside, "o.txt").readText())
    }

    @Test
    fun destinationReachedThroughSymlinkIntoSourceIsRejected() = runTest {
        val p = local()
        val base = tmp.newFolder("b2")
        val src = File(base, "src").apply { mkdirs() }
        File(src, "sub").mkdirs()
        File(src, "a.txt").writeText("A")
        val viaLink = File(base, "viaLink")
        link(viaLink, File(src, "sub").absolutePath)

        try {
            engine(p).execute(
                TransferRequest("j", TransferOperation.COPY, listOf(vfs(p, src)), viaLink.absolutePath)
            ) { ConflictDecision(ConflictAction.OVERWRITE) }
            fail("harus ditolak")
        } catch (e: TransferException) {
            assertTrue(e.message!!.contains("dirinya sendiri"))
        }
        assertEquals("tak ada penulisan", 0, File(src, "sub").listFiles()!!.size)
    }

    @Test
    fun copyFolderIntoItsOwnChildIsRejected() = runTest {
        val p = local()
        val src = tmp.newFolder("own")
        val child = File(src, "child").apply { mkdirs() }
        try {
            engine(p).execute(
                TransferRequest("j", TransferOperation.COPY, listOf(vfs(p, src)), child.absolutePath)
            ) { ConflictDecision(ConflictAction.OVERWRITE) }
            fail("harus ditolak")
        } catch (e: TransferException) {
            assertTrue(e.message!!.contains("dirinya sendiri"))
        }
    }

    // --- provider palsu: loop NON-symlink (mis. bind mount) yang lolos filter symlink ---

    private class WritesCounter(
        override val providerId: String,
        private val listing: (String) -> List<VfsFile>,
        private val canonical: ((String) -> String)? = null
    ) : VfsProvider {
        var writes = 0
        override suspend fun connect() = Result.success(Unit)
        override suspend fun disconnect() = Unit
        override suspend fun isConnected() = true
        override suspend fun listFiles(path: String) = Result.success(listing(path))
        override suspend fun openInputStream(path: String): InputStream = ByteArrayInputStream(ByteArray(1))
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream {
            writes++; return ByteArrayOutputStream()
        }
        override suspend fun createDirectory(path: String): Result<Unit> { writes++; return Result.success(Unit) }
        override suspend fun delete(path: String, recursive: Boolean) = Result.success(Unit)
        override suspend fun rename(oldPath: String, newPath: String) = Result.failure<Unit>(UnsupportedOperationException())
        override suspend fun exists(path: String) = path == "/dest"
        override suspend fun canonicalPathOrNull(path: String): String? = canonical?.invoke(path)
        override val canonicalPathIsCheap: Boolean get() = canonical != null
    }

    private fun d(path: String) = VfsFile(path.substringAfterLast('/'), path, true, 0L, 0L, "src")

    @Test
    fun cycleByCanonicalPathStopsBeforeAnyWrite() = runTest {
        // /r/x/x/x/... semua dikanonisasi ke /r/x -> siklus
        val src = WritesCounter("src", { path -> listOf(d("$path/x")) }, { "/r/x" })
        val dest = WritesCounter("dst", { emptyList() })
        try {
            TransferEngine(src, dest, ioDispatcher = StandardTestDispatcher(testScheduler)).execute(
                TransferRequest("j", TransferOperation.COPY, listOf(d("/r")), "/dest")
            ) { ConflictDecision(ConflictAction.OVERWRITE) }
            fail("harus gagal")
        } catch (e: TransferException) {
            assertTrue(e.message!!.contains("loop"))
        }
        assertEquals("tak ada penulisan sama sekali", 0, dest.writes)
    }

    @Test
    fun runawayDepthStopsAtLimitWithClearErrorNotStackOverflow() = runTest {
        var listed = 0
        val src = WritesCounter("src", { path -> listed++; listOf(d("$path/n")) })
        val dest = WritesCounter("dst", { emptyList() })
        try {
            TransferEngine(src, dest, ioDispatcher = StandardTestDispatcher(testScheduler)).execute(
                TransferRequest("j", TransferOperation.COPY, listOf(d("/r")), "/dest")
            ) { ConflictDecision(ConflictAction.OVERWRITE) }
            fail("harus gagal")
        } catch (e: TransferException) {
            assertTrue(e.message!!.contains("terlalu dalam"))
        }
        assertEquals(TransferEngine.MAX_RECURSION_DEPTH, listed)
        assertEquals(0, dest.writes)
    }

    @Test
    fun deepButFiniteTreeBelowLimitStillCopies() = runTest {
        val depth = TransferEngine.MAX_RECURSION_DEPTH - 2
        val src = WritesCounter("src", { path ->
            val level = path.count { it == '/' }
            if (level <= depth) listOf(d("$path/n")) else listOf(
                VfsFile("leaf.txt", "$path/leaf.txt", false, 1L, 0L, "src")
            )
        })
        val dest = WritesCounter("dst", { emptyList() })
        val result = TransferEngine(src, dest, ioDispatcher = StandardTestDispatcher(testScheduler)).execute(
            TransferRequest("j", TransferOperation.COPY, listOf(d("/r")), "/dest")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }
        assertEquals(1, result.filesTransferred)
        assertEquals(0, result.symlinksSkipped)
    }

    @Test
    fun symlinkOnFakeProviderIsSkippedWithoutListingIt() = runTest {
        val listedPaths = mutableListOf<String>()
        val src = WritesCounter("src", { path ->
            listedPaths += path
            when (path) {
                "/r" -> listOf(
                    VfsFile("up", "/r/up", true, 0L, 0L, "src", isSymlink = true),
                    VfsFile("ln.txt", "/r/ln.txt", false, 9L, 0L, "src", isSymlink = true),
                    VfsFile("ok.txt", "/r/ok.txt", false, 1L, 0L, "src")
                )
                else -> emptyList()
            }
        })
        val dest = WritesCounter("dst", { emptyList() })
        val result = TransferEngine(src, dest, ioDispatcher = StandardTestDispatcher(testScheduler)).execute(
            TransferRequest("j", TransferOperation.COPY, listOf(d("/r")), "/dest")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }
        assertEquals(listOf("/r"), listedPaths)
        assertEquals(1, result.filesTransferred)
        assertEquals(2, result.symlinksSkipped)
        assertEquals(0, result.filesSkipped)
    }
}
