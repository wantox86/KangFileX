package com.wantox86.kangfilex.data.sftp

import com.wantox86.kangfilex.data.local.LocalVfsProvider
import com.wantox86.kangfilex.data.ssh.FakeKnownHostStore
import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.transfer.ConflictAction
import com.wantox86.kangfilex.domain.transfer.ConflictDecision
import com.wantox86.kangfilex.domain.transfer.ProgressMath
import com.wantox86.kangfilex.domain.transfer.TransferEngine
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferProgress
import com.wantox86.kangfilex.domain.transfer.TransferRequest
import com.wantox86.kangfilex.domain.vfs.HostKeyConfirmer
import com.wantox86.kangfilex.domain.vfs.HostKeyDecision
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Tes integrasi MANUAL KF-30/KF-31 terhadap server SFTP sungguhan (container sementara). Dilewati kecuali
 * `KF_SFTP_IT_HOST` (+ USER/PASSWORD/PORT) dan `KF_SFTP_IT_SYMROOT` diset; tidak ada credential di repo.
 *
 * Struktur yang harus disiapkan di server di bawah $KF_SFTP_IT_SYMROOT (mis. lewat `docker exec`):
 * ```
 * tree/real.txt="REAL"  tree/sub/inner.txt="INNER"
 * tree/up -> ..   tree/self -> .   tree/sub/loop -> ../..   tree/dangling -> /nonexistent
 * tree/lf -> real.txt   tree/ld -> sub   tree/a -> a
 * keep/precious.txt="KEEP"
 * deltree/x.txt  deltree/tokeep -> ../keep  deltree/up -> ..
 * movetree/m.txt  movetree/mup -> ..
 * many/target.txt  many/l001..l200 -> target.txt
 * mvloop/data.txt  mvloop/inner/x.txt  lnkmv -> mvloop        (M2: MOVE folder ke symlink ke dirinya sendiri)
 * folder bernama "glob[1]" + bintang (karakter glob)           (realpath tidak boleh di-quote)
 * ```
 * Opsional: `KF_SFTP_IT_BIG=1` menjalankan upload+download file sparse 3 GiB (butuh >= ~7 GB disk bebas).
 * Catatan: container server dengan `--memory 128m` terbukti meng-OOM-kill sftp-server di sekitar 2 GiB (cgroup
 * + dirty page); pakai >= 512m untuk tes ini. Itu artefak server uji, bukan galat aplikasi.
 */
class SftpSymlinkIntegrationManualTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val env = System.getenv()
    private val host = env["KF_SFTP_IT_HOST"]
    private val port = env["KF_SFTP_IT_PORT"]?.toIntOrNull() ?: 22
    private val user = env["KF_SFTP_IT_USER"]
    private val password = env["KF_SFTP_IT_PASSWORD"]
    private val sym = env["KF_SFTP_IT_SYMROOT"]

    private fun requireServer() = assumeTrue(
        "KF_SFTP_IT_* / SYMROOT tidak diset: dilewati",
        host != null && user != null && password != null && sym != null
    )

    private suspend fun connected(): SftpVfsProvider {
        val cfg = ServerConfig(
            id = "it-" + System.nanoTime(), label = "it", protocol = ProtocolType.SFTP,
            host = host!!, port = port, rootPath = sym!!, username = user, authType = AuthType.PASSWORD
        )
        val p = SftpVfsProvider(
            cfg, password,
            JschSftpConnector(FakeKnownHostStore(), HostKeyConfirmer { HostKeyDecision.TRUST }, 8_000, 30_000)
        )
        val c = p.connect()
        assertTrue(c.exceptionOrNull()?.toString(), c.isSuccess)
        return p
    }

    private fun engine(src: SftpVfsProvider, local: LocalVfsProvider, srcIsSftp: Boolean = true) =
        if (srcIsSftp) TransferEngine(src, local) else TransferEngine(local, src)

    @Test
    fun listingFlagsAllSymlinkKindsIncludingDanglingAndSelfLoop() = runBlocking {
        requireServer()
        val p = connected()
        val by = p.listFiles("$sym/tree").getOrThrow().associateBy { it.name }
        for (n in listOf("up", "self", "dangling", "lf", "ld", "a")) assertTrue("$n symlink", by.getValue(n).isSymlink)
        assertFalse(by.getValue("real.txt").isSymlink)
        assertFalse(by.getValue("sub").isSymlink)
        assertTrue("ld -> folder tampil sebagai folder", by.getValue("ld").isDirectory)
        assertTrue("up -> .. tampil sebagai folder", by.getValue("up").isDirectory)
        assertFalse("dangling bukan folder", by.getValue("dangling").isDirectory)
        assertFalse("a -> a (loop) bukan folder", by.getValue("a").isDirectory)
        assertFalse(by.getValue("lf").isDirectory)
        p.disconnect()
    }

    @Test
    fun listingFolderWith200SymlinksFlagsAllDespiteStatBudget() = runBlocking {
        requireServer()
        val p = connected()
        val t0 = System.nanoTime()
        val all = p.listFiles("$sym/many").getOrThrow()
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("IT list(201 entries, 200 symlink) = $ms ms")
        assertEquals(201, all.size)
        assertEquals(200, all.count { it.isSymlink })
        assertTrue("anggaran stat ${MAX_SYMLINK_TARGET_STATS}", MAX_SYMLINK_TARGET_STATS < 200)
        p.disconnect()
    }

    @Test
    fun copyDownTerminatesAndSkipsSymlinks() = runBlocking {
        requireServer()
        val p = connected()
        val local = LocalVfsProvider()
        val dst = tmp.newFolder("down")
        val src = p.listFiles(sym!!).getOrThrow().first { it.name == "tree" }
        val progress = mutableListOf<TransferProgress>()

        val r = engine(p, local).execute(
            TransferRequest("j", TransferOperation.COPY, listOf(src), dst.absolutePath, "local"),
            onProgress = { progress += it }
        ) { ConflictDecision(ConflictAction.OVERWRITE) }

        assertEquals(2, r.filesTransferred)
        assertEquals(7, r.symlinksSkipped)
        assertTrue(r.errors.toString(), r.errors.isEmpty())
        assertEquals("REAL", File(dst, "tree/real.txt").readText())
        assertEquals("INNER", File(dst, "tree/sub/inner.txt").readText())
        assertEquals(setOf("real.txt", "sub"), File(dst, "tree").list()!!.toSet())
        assertEquals(100, ProgressMath.percent(progress.last().bytesTransferred, progress.last().totalBytes))
        p.disconnect()
    }

    @Test
    fun uploadFromLocalTreeWithSymlinkLoopSkipsLinks() = runBlocking {
        requireServer()
        val p = connected()
        val local = LocalVfsProvider()
        val base = tmp.newFolder("up")
        val tree = File(base, "uptree").apply { mkdirs() }
        File(tree, "a.txt").writeText("A")
        Files.createSymbolicLink(File(tree, "up").toPath(), Paths.get(".."))
        Files.createSymbolicLink(File(tree, "self").toPath(), Paths.get("."))
        val remoteDest = "$sym/kfdev3031-upload-${System.nanoTime()}"
        val src = local.listFiles(base.absolutePath).getOrThrow().first { it.name == "uptree" }
        try {
            val r = engine(p, local, srcIsSftp = false).execute(
                TransferRequest("j", TransferOperation.COPY, listOf(src), remoteDest, p.providerId)
            ) { ConflictDecision(ConflictAction.OVERWRITE) }
            assertEquals(1, r.filesTransferred)
            assertEquals(2, r.symlinksSkipped)
            assertEquals(listOf("a.txt"), p.listFiles("$remoteDest/uptree").getOrThrow().map { it.name })
        } finally {
            p.delete(remoteDest, recursive = true)
            p.disconnect()
        }
    }

    @Test
    fun moveDownKeepsSymlinksAndSourceFolderOnServer() = runBlocking {
        requireServer()
        val p = connected()
        val local = LocalVfsProvider()
        val dst = tmp.newFolder("mv")
        File(dst, "movetree").mkdirs() // merge -> jalur copy+delete (bukan rename)
        val src = p.listFiles(sym!!).getOrThrow().first { it.name == "movetree" }
        val r = engine(p, local).execute(
            TransferRequest("j", TransferOperation.MOVE, listOf(src), dst.absolutePath, "local")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }
        assertEquals(1, r.filesTransferred)
        assertEquals(1, r.symlinksSkipped)
        val left = p.listFiles("$sym/movetree").getOrThrow().map { it.name }
        assertEquals("symlink & folder sumber dipertahankan, m.txt sudah dipindah", listOf("mup"), left)
        assertTrue(File(dst, "movetree/m.txt").exists())
        p.disconnect()
    }

    @Test
    fun recursiveDeleteRemovesLinksButNotTargets() = runBlocking {
        requireServer()
        val p = connected()
        val del = p.delete("$sym/deltree", recursive = true)
        assertTrue(del.exceptionOrNull()?.toString(), del.isSuccess)
        assertFalse(p.exists("$sym/deltree"))
        assertTrue("target symlink tak boleh terhapus", p.exists("$sym/keep/precious.txt"))
        assertTrue("induk (via up -> ..) tak boleh terhapus", p.exists("$sym/tree/real.txt"))
        p.disconnect()
    }

    @Test
    fun realpathResolvesSymlinksAndDoesNotGlobQuote() = runBlocking {
        requireServer()
        val p = connected()
        val root = p.canonicalPathOrNull(sym!!)!!
        assertEquals("$root/tree/sub", p.canonicalPathOrNull("$sym/tree/ld"))
        assertEquals("up -> .. selesai ke induk tree", root, p.canonicalPathOrNull("$sym/tree/up"))
        assertEquals("$root/mvloop", p.canonicalPathOrNull("$sym/lnkmv"))
        // nama berisi karakter glob harus diteruskan apa adanya (jsch realpath tidak meng-unquote)
        assertEquals("$root/glob[1]*", p.canonicalPathOrNull("$sym/glob[1]*"))
        p.disconnect()
    }

    @Test
    fun moveFolderIntoSymlinkToItselfIsRefusedAndDataIntact() = runBlocking {
        requireServer()
        val p = connected()
        val src = p.listFiles(sym!!).getOrThrow().first { it.name == "mvloop" }
        try {
            TransferEngine(p, p).execute(
                TransferRequest("j", TransferOperation.MOVE, listOf(src), "$sym/lnkmv")
            ) { ConflictDecision(ConflictAction.OVERWRITE) }
            org.junit.Assert.fail("harus ditolak")
        } catch (e: com.wantox86.kangfilex.domain.transfer.TransferException) {
            assertTrue(e.message, e.message!!.contains("dirinya sendiri"))
        }
        assertTrue(p.exists("$sym/mvloop/data.txt"))
        assertTrue(p.exists("$sym/mvloop/inner/x.txt"))
        assertFalse("tak boleh ada mvloop/mvloop", p.exists("$sym/mvloop/mvloop"))
        p.disconnect()
    }

    @Test
    fun largeSparseFileRoundTripOverTwoGiB() = runBlocking {
        requireServer()
        assumeTrue("KF_SFTP_IT_BIG tidak diset", env["KF_SFTP_IT_BIG"] == "1")
        val size = 3L * 1024 * 1024 * 1024
        val p = connected()
        val local = LocalVfsProvider()
        val srcDir = tmp.newFolder("bigsrc")
        val f = File(srcDir, "big3g.bin")
        RandomAccessFile(f, "rw").use { it.setLength(size) } // sparse; byte terakhir diberi tanda
        RandomAccessFile(f, "rw").use { it.seek(size - 1); it.write(0x7A) }
        val remoteDir = "$sym/kfdev3031-big-${System.nanoTime()}"
        try {
            val vf = local.listFiles(srcDir.absolutePath).getOrThrow().single()
            assertEquals(size, vf.size)
            val up = mutableListOf<TransferProgress>()
            val r1 = engine(p, local, srcIsSftp = false).execute(
                TransferRequest("up", TransferOperation.COPY, listOf(vf), remoteDir, p.providerId), { up += it }
            ) { ConflictDecision(ConflictAction.OVERWRITE) }
            assertTrue(r1.errors.toString(), r1.errors.isEmpty())
            assertEquals(size, r1.bytesTransferred)
            val remote = p.listFiles(remoteDir).getOrThrow().single()
            assertEquals("ukuran di server", size, remote.size)
            assertEquals(100, ProgressMath.percent(up.last().bytesTransferred, up.last().totalBytes))

            val back = tmp.newFolder("bigdst")
            val r2 = engine(p, local).execute(
                TransferRequest("down", TransferOperation.COPY, listOf(remote), back.absolutePath, "local")
            ) { ConflictDecision(ConflictAction.OVERWRITE) }
            assertEquals(size, r2.bytesTransferred)
            val got = File(back, "big3g.bin")
            assertEquals(size, got.length())
            RandomAccessFile(got, "r").use { it.seek(size - 1); assertEquals(0x7A, it.read()) }
        } finally {
            p.delete(remoteDir, recursive = true)
            p.disconnect()
        }
    }
}
