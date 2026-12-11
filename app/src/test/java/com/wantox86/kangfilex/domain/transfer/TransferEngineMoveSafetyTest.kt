package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.data.local.LocalVfsProvider
import com.wantox86.kangfilex.data.sftp.FakeSftpConnector
import com.wantox86.kangfilex.data.sftp.FakeSftpFs
import com.wantox86.kangfilex.data.sftp.SftpVfsProvider
import com.wantox86.kangfilex.data.sftp.sftpConfig
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

/**
 * M2: MOVE folder ke tujuan yang dicapai lewat symlink ke folder sumber itu sendiri (L -> S, pindahkan S ke L)
 * harus DITOLAK sebelum ada penulisan, juga pada provider yang tak bisa memberi path kanonis (FTP/SMB/SFTP tanpa
 * realpath). Tanpa itu: salinan ke S/S lalu hapus rekursif S membuang seluruh data.
 */
class TransferEngineMoveSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun TestScope.sftp(c: FakeSftpConnector) =
        SftpVfsProvider(sftpConfig(), "pw", c, StandardTestDispatcher(testScheduler))

    private fun TestScope.engine(src: VfsProvider, dst: VfsProvider = src) =
        TransferEngine(src, dst, ioDispatcher = StandardTestDispatcher(testScheduler))

    private fun fsWithLink(): FakeSftpConnector {
        val c = FakeSftpConnector()
        c.fs.dir("/p"); c.fs.dir("/p/S"); c.fs.file("/p/S/a.txt", "A"); c.fs.dir("/p/S/sub"); c.fs.file("/p/S/sub/b.txt", "B")
        c.fs.link("/p/L", toDir = true, target = "/p/S")
        c.fs.dir("/q")
        return c
    }

    private suspend fun moveS(e: TransferEngine, p: VfsProvider, dest: String): TransferResult {
        val s = p.listFiles("/p").getOrThrow().first { it.name == "S" }
        return e.execute(TransferRequest("j", TransferOperation.MOVE, listOf(s), dest)) { ConflictDecision(ConflictAction.OVERWRITE) }
    }

    private fun assertNoMutation(fs: FakeSftpFs) {
        assertTrue("tak ada penulisan/hapus: ${fs.ops}", fs.ops.none { it.startsWith("mkdir") || it.startsWith("put") || it.startsWith("rm") || it.startsWith("mv") })
        assertTrue(fs.nodes.keys.containsAll(listOf("/p/S", "/p/S/a.txt", "/p/S/sub", "/p/S/sub/b.txt", "/p/L")))
    }

    @Test
    fun moveFolderIntoSymlinkToItselfIsRefusedViaRealpath() = runTest {
        val c = fsWithLink()
        val p = sftp(c)
        assertEquals("/p/S", p.canonicalPathOrNull("/p/L"))
        try {
            moveS(engine(p), p, "/p/L"); fail("harus ditolak")
        } catch (e: TransferException) {
            assertTrue(e.message!!.contains("dirinya sendiri"))
        }
        assertNoMutation(c.fs)
    }

    @Test
    fun moveFolderIntoSymlinkToItselfIsRefusedEvenWhenRealpathFails() = runTest {
        val c = fsWithLink().also { it.fs.realpathEnabled = false }
        val p = sftp(c)
        assertNull("realpath gagal -> tak diketahui, bukan identitas", p.canonicalPathOrNull("/p/L"))
        try {
            moveS(engine(p), p, "/p/L"); fail("harus ditolak")
        } catch (e: TransferException) {
            assertTrue(e.message!!, e.message!!.contains("symlink 'L'"))
        }
        assertNoMutation(c.fs)
    }

    @Test
    fun nestedDestinationBelowSymlinkIsAlsoRefusedWhenCanonicalUnknown() = runTest {
        val c = fsWithLink().also { it.fs.realpathEnabled = false }
        val p = sftp(c)
        try {
            moveS(engine(p), p, "/p/L/sub"); fail("harus ditolak")
        } catch (e: TransferException) {
            assertTrue(e.message!!.contains("symlink 'L'"))
        }
        assertNoMutation(c.fs)
    }

    @Test
    fun unverifiablePathIsRefusedFailSafe() = runTest {
        val c = fsWithLink().also { it.fs.realpathEnabled = false }
        val p = sftp(c)
        val s = p.listFiles("/p").getOrThrow().first { it.name == "S" }
        c.fs.injected.clear()
        // listing "/" gagal -> jalur tujuan tak bisa diperiksa -> MOVE folder ditolak
        val failing = object : VfsProvider by p {
            override suspend fun listFiles(path: String) =
                if (path == "/") Result.failure(java.io.IOException("ditolak")) else p.listFiles(path)
        }
        try {
            engine(failing).execute(TransferRequest("j", TransferOperation.MOVE, listOf(s), "/q")) { ConflictDecision(ConflictAction.OVERWRITE) }
            fail("harus ditolak")
        } catch (e: TransferException) {
            assertTrue(e.message!!.contains("tidak bisa diverifikasi"))
        }
        assertNoMutation(c.fs)
    }

    @Test
    fun sanityMoveToPlainDestinationStillWorksWithAndWithoutRealpath() = runTest {
        for (realpath in listOf(true, false)) {
            val c = fsWithLink().also { it.fs.realpathEnabled = realpath }
            val p = sftp(c)
            val r = moveS(engine(p), p, "/q")
            assertTrue("realpath=$realpath: ${r.errors}", r.errors.isEmpty())
            assertTrue(c.fs.nodes.containsKey("/q/S"))
            assertFalse(c.fs.nodes.containsKey("/p/S"))
        }
    }

    @Test
    fun sanityMoveFileThroughSymlinkIsNotBlocked() = runTest {
        val c = fsWithLink().also { it.fs.realpathEnabled = false }
        val p = sftp(c)
        val f = p.listFiles("/p/S").getOrThrow().first { it.name == "a.txt" }
        val r = engine(p).execute(TransferRequest("j", TransferOperation.MOVE, listOf(f), "/q")) { ConflictDecision(ConflictAction.OVERWRITE) }
        assertTrue(r.errors.isEmpty())
    }

    @Test
    fun localMoveIntoSymlinkToItselfStillRefused() = runTest {
        val p = LocalVfsProvider(ioDispatcher = StandardTestDispatcher(testScheduler))
        val base = tmp.newFolder("b")
        val s = File(base, "S").apply { mkdirs() }
        File(s, "a.txt").writeText("A")
        val l = File(base, "L")
        try {
            Files.createSymbolicLink(l.toPath(), s.toPath())
        } catch (_: UnsupportedOperationException) {
            Assume.assumeTrue(false)
        }
        val src = VfsFile("S", s.absolutePath, true, 0L, 0L, p.providerId)
        try {
            engine(p).execute(TransferRequest("j", TransferOperation.MOVE, listOf(src), l.absolutePath)) { ConflictDecision(ConflictAction.OVERWRITE) }
            fail()
        } catch (e: TransferException) {
            assertTrue(e.message!!.contains("dirinya sendiri"))
        }
        assertEquals("A", File(s, "a.txt").readText())
    }

    // --- invarian terakhir sebelum hapus folder sumber ---

    private class ShiftingProvider(private val shift: Boolean = true) : VfsProvider {
        override val providerId = "x"
        var writes = 0
        val deletes = mutableListOf<String>()
        private val created = mutableSetOf("/dest")
        private val destFiles = mutableMapOf<String, Int>()
        override suspend fun connect() = Result.success(Unit)
        override suspend fun disconnect() = Unit
        override suspend fun isConnected() = true
        override suspend fun listFiles(path: String): Result<List<VfsFile>> = when (path) {
            "/r" -> Result.success(listOf(VfsFile("a", "/r/a", false, 1L, 0L, "x")))
            else -> Result.success(destFiles.filterKeys { it.substringBeforeLast('/') == path }
                .map { (k, v) -> VfsFile(k.substringAfterLast('/'), k, false, v.toLong(), 0L, "x") })
        }
        override suspend fun openInputStream(path: String): InputStream = ByteArrayInputStream(ByteArray(1))
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream {
            writes++
            return object : ByteArrayOutputStream() {
                override fun close() { destFiles[path] = size(); created += path }
            }
        }
        override suspend fun createDirectory(path: String): Result<Unit> { writes++; created += path; return Result.success(Unit) }
        override suspend fun delete(path: String, recursive: Boolean): Result<Unit> { deletes += path; return Result.success(Unit) }
        override suspend fun rename(oldPath: String, newPath: String) = Result.failure<Unit>(UnsupportedOperationException())
        override suspend fun exists(path: String) = path in created
        // Identitas sebelum penulisan pertama; sesudahnya "/dest/**" ternyata alias dari "/r/copy/**" (mis. link baru).
        override suspend fun canonicalPathOrNull(path: String): String? =
            if (shift && writes > 0 && path.startsWith("/dest")) "/r/copy" + path.removePrefix("/dest") else path
    }

    @Test
    fun sourceFolderIsKeptWhenDestinationTurnsOutToBeInsideIt() = runTest {
        val p = ShiftingProvider()
        val src = VfsFile("r", "/r", true, 0L, 0L, "x")
        val r = engine(p).execute(TransferRequest("j", TransferOperation.MOVE, listOf(src), "/dest")) { ConflictDecision(ConflictAction.OVERWRITE) }
        assertTrue("sumber tak boleh dihapus: ${p.deletes}", p.deletes.none { it == "/r" })
        assertTrue(r.errors.any { it.contains("sengaja dipertahankan") })
    }

    @Test
    fun sanitySourceFolderIsDeletedWhenDestinationIsOutside() = runTest {
        val p = ShiftingProvider(shift = false)
        val src = VfsFile("r", "/r", true, 0L, 0L, "x")
        val r = engine(p).execute(TransferRequest("j", TransferOperation.MOVE, listOf(src), "/dest")) { ConflictDecision(ConflictAction.OVERWRITE) }
        assertTrue(r.errors.toString(), r.errors.isEmpty())
        assertTrue(p.deletes.contains("/r"))
    }
}
