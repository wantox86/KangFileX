package com.wantox86.kangfilex.data.smb

import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.transfer.ConflictAction
import com.wantox86.kangfilex.domain.transfer.ConflictDecision
import com.wantox86.kangfilex.domain.transfer.TransferEngine
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Tes integrasi MANUAL KF-30/31 (F1/F2) terhadap server SMB/Samba SEMENTARA. Dilewati kecuali env berikut terisi;
 * tidak ada credential di repo. Jangan arahkan ke server nyata: tes ini MENGHAPUS/MEMINDAH data di `$KF_SMB_IT_ROOT`.
 *
 *  KF_SMB_IT_HOST, KF_SMB_IT_PORT, KF_SMB_IT_USER, KF_SMB_IT_PASSWORD, KF_SMB_IT_SHARE, KF_SMB_IT_ROOT (folder kerja)
 *
 * Struktur di share (relatif; symlink dibuat lewat `docker exec ln -s`; Samba `follow symlinks = yes`):
 * ```
 * ROOT/mv1/S/a.txt="AAA"  S/sub/b.txt="BBB"   ROOT/mv1/L -> S
 * ROOT/mv2/S2/a.txt="AAA"  ROOT/mv2/D/
 * ROOT/del1/tree/real.txt  tree/d/inner.txt  tree/lnk -> ../outside      ROOT/del1/outside/precious.txt="KEEP"
 * ROOT/del2/tree/x/k.txt   tree/y -> x
 * ROOT/mr1/p/S/keep.txt  S/sub/x.txt   ROOT/mr1/p/L -> S                      (ronde 4, MAJOR-1: hapus root alias saudara)
 * ROOT/mj2/P/S/a.txt  S/sub/b.txt      ROOT/mj2/L -> P                         (MAJOR-2: OVERWRITE/MOVE S ke alias induk)
 * ROOT/mj2f/S/a.txt                    ROOT/mj2f/L -> S                        (MAJOR-2: file tunggal ke alias folder induknya)
 * ROOT/b1/p/S/{a.txt,big.bin,sub/c.bin}  ROOT/b1/p/L -> S                      (B-1: MOVE S ke L/sub, tak ada file pindah)
 * ROOT/mv3/P/S/{a.txt,sub/b.txt}  ROOT/mv3/D/S/{a.txt(lama),z.txt}  ROOT/mv3/P/f.txt  ROOT/mv3/D/f.txt   (sanity sah)
 * ```
 * Server uji: `dperson/samba` dengan VOLUME DOCKER BIASA, `vfs objects` kosong, `follow symlinks = yes`, `wide links` default.
 */
class SmbSymlinkIntegrationManualTest {

    private val env = System.getenv()
    private val host = env["KF_SMB_IT_HOST"]
    private val root = (env["KF_SMB_IT_ROOT"] ?: "kfit").trim('/')

    private fun provider(): SmbVfsProvider {
        assumeTrue("KF_SMB_IT_* tidak diset: tes integrasi manual dilewati", host != null && env["KF_SMB_IT_PASSWORD"] != null)
        val config = ServerConfig(
            id = "it-smb", label = "it", protocol = ProtocolType.SMB, host = host!!,
            port = env["KF_SMB_IT_PORT"]?.toIntOrNull() ?: 445, rootPath = "/",
            username = env["KF_SMB_IT_USER"], authType = AuthType.PASSWORD, shareName = env["KF_SMB_IT_SHARE"] ?: "share"
        )
        return SmbVfsProvider(config, env["KF_SMB_IT_PASSWORD"])
    }

    private suspend fun SmbVfsProvider.entry(path: String): VfsFile =
        listFiles(path.substringBeforeLast('/').ifEmpty { "/" }).getOrThrow().first { it.name == path.substringAfterLast('/') }

    private suspend fun SmbVfsProvider.text(path: String) =
        openInputStream(path).use { String(it.readBytes()) }

    @Test
    fun moveFolderIntoServerSideSymlinkToItselfKeepsSourceAndData() = runBlocking {
        val p = provider()
        assertTrue(p.connect().isSuccess)
        val s = p.entry("/$root/mv1/S")
        val l = p.entry("/$root/mv1/L")
        println("[SMB-IT] listing L: isDirectory=${l.isDirectory} isSymlink=${l.isSymlink} (Samba melaporkan symlink sbg folder biasa bila false)")
        val result = try {
            TransferEngine(p).execute(
                TransferRequest("j", TransferOperation.MOVE, listOf(s), "/$root/mv1/L")
            ) { ConflictDecision(ConflictAction.OVERWRITE) }
        } catch (e: Exception) {
            println("[SMB-IT] execute melempar: ${e.message}")
            null
        }
        println("[SMB-IT] hasil MOVE S->L: errors=${result?.errors} transferred=${result?.filesTransferred}")
        assertTrue("sumber S harus tetap ada", p.exists("/$root/mv1/S"))
        assertEquals("AAA", p.text("/$root/mv1/S/a.txt").let { it })
        assertEquals("BBB", p.text("/$root/mv1/S/sub/b.txt"))
        println("[SMB-IT] isi S sesudah: " + p.listFiles("/$root/mv1/S").getOrThrow().map { it.name })
    }

    @Test
    fun legitimateMoveStillRemovesSource() = runBlocking {
        val p = provider()
        assertTrue(p.connect().isSuccess)
        val result = TransferEngine(p).execute(
            TransferRequest("j", TransferOperation.MOVE, listOf(p.entry("/$root/mv2/S2")), "/$root/mv2/D")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertTrue(!p.exists("/$root/mv2/S2"))
        assertEquals("AAA", p.text("/$root/mv2/D/S2/a.txt"))
    }

    /** OBSERVASI jujur: apa yang Samba lakukan pada hapus rekursif folder berisi symlink-ke-folder-di-luar-pohon. */
    @Test
    fun observeDeleteOfFolderContainingSymlinkToOutsideFolder() = runBlocking {
        val p = provider()
        assertTrue(p.connect().isSuccess)
        val lnk = p.listFiles("/$root/del1/tree").getOrThrow().first { it.name == "lnk" }
        println("[SMB-IT] del1 lnk: isDirectory=${lnk.isDirectory} isSymlink=${lnk.isSymlink}")
        val r = p.delete("/$root/del1/tree", recursive = true)
        println("[SMB-IT] hapus del1/tree: success=${r.isSuccess} err=${r.exceptionOrNull()?.message}")
        println("[SMB-IT] outside/precious.txt masih ada? ${p.exists("/$root/del1/outside/precious.txt")}")
        println("[SMB-IT] tree masih ada? ${p.exists("/$root/del1/tree")}")
    }

    /** Symlink ke folder LAIN di pohon yang sama: harus ditolak (FileId duplikat) bila Samba melaporkan FileId. */
    @Test
    fun observeDeleteOfFolderContainingSymlinkToSiblingInsideTree() = runBlocking {
        val p = provider()
        assertTrue(p.connect().isSuccess)
        val kids = p.listFiles("/$root/del2/tree").getOrThrow()
        println("[SMB-IT] del2 anak: " + kids.map { "${it.name}(dir=${it.isDirectory},sym=${it.isSymlink})" })
        val r = p.delete("/$root/del2/tree", recursive = true)
        println("[SMB-IT] hapus del2/tree: success=${r.isSuccess} err=${r.exceptionOrNull()?.message}")
        println("[SMB-IT] del2/tree/x/k.txt masih ada? ${p.exists("/$root/del2/tree/x/k.txt")}")
    }

    /** Snapshot tata letak rekursif (path -> ukuran; folder = -1) untuk membandingkan sebelum/sesudah. */
    private suspend fun SmbVfsProvider.layout(path: String, out: MutableMap<String, Long> = sortedMapOf(), depth: Int = 0): Map<String, Long> {
        if (depth > 8) return out
        for (c in listFiles(path).getOrThrow()) {
            // alias tampil sebagai folder biasa; jangan ikuti nama yang diawali L (alias) agar snapshot tak berulang
            if (c.name == "L") { out[c.path] = -2L; continue }
            out[c.path] = if (c.isDirectory) -1L else c.size
            if (c.isDirectory) layout(c.path, out, depth + 1)
        }
        return out
    }

    @Test
    fun r4Major1DeleteRootThatIsAliasOfSiblingIsRefusedAndTargetUntouched() = runBlocking {
        val p = provider()
        assertTrue(p.connect().isSuccess)
        val l = p.entry("/$root/mr1/p/L")
        val sRef = p.entry("/$root/mr1/p/S")
        println("[SMB-IT] mr1 L: dir=${l.isDirectory} sym=${l.isSymlink} fileId=${l.fileId}; S fileId=${sRef.fileId}")
        val before = p.layout("/$root/mr1/p")
        val r = p.delete("/$root/mr1/p/L", recursive = true)
        println("[SMB-IT] mr1 hapus L: success=${r.isSuccess} err=${r.exceptionOrNull()?.message}")
        assertTrue("harus ditolak", r.isFailure)
        assertEquals("keep.txt", p.listFiles("/$root/mr1/p/S").getOrThrow().first { !it.isDirectory }.name)
        assertEquals(before, p.layout("/$root/mr1/p"))
    }

    @Test
    fun r4Major2OverwriteMoveOfFolderOntoItsParentAliasIsRefused() = runBlocking {
        val p = provider()
        assertTrue(p.connect().isSuccess)
        val before = p.layout("/$root/mj2/P")
        val s = p.entry("/$root/mj2/P/S")
        val result = try {
            TransferEngine(p).execute(TransferRequest("j", TransferOperation.MOVE, listOf(s), "/$root/mj2/L")) {
                println("[SMB-IT] mj2 konflik dialog: existing=${it.existingDest?.fileId} src=${it.sourceFile.fileId}")
                ConflictDecision(ConflictAction.OVERWRITE)
            }
        } catch (e: Exception) { println("[SMB-IT] mj2 execute melempar: ${e.message}"); null }
        println("[SMB-IT] mj2 hasil: errors=${result?.errors} transferred=${result?.filesTransferred}")
        assertEquals("AAA", p.text("/$root/mj2/P/S/a.txt"))
        assertEquals("BBB", p.text("/$root/mj2/P/S/sub/b.txt"))
        assertEquals(before, p.layout("/$root/mj2/P"))
    }

    @Test
    fun r4Major2OverwriteSingleFileOntoItselfThroughAliasIsRefused() = runBlocking {
        val p = provider()
        assertTrue(p.connect().isSuccess)
        val f = p.entry("/$root/mj2f/S/a.txt")
        val result = try {
            TransferEngine(p).execute(TransferRequest("j", TransferOperation.MOVE, listOf(f), "/$root/mj2f/L")) {
                ConflictDecision(ConflictAction.OVERWRITE)
            }
        } catch (e: Exception) { println("[SMB-IT] mj2f execute melempar: ${e.message}"); null }
        println("[SMB-IT] mj2f hasil: errors=${result?.errors}")
        assertEquals("file tidak ter-truncate/hilang", "AAA", p.text("/$root/mj2f/S/a.txt"))
    }

    @Test
    fun r4B1MoveFolderIntoAliasOfOwnSubfolderMovesNothing() = runBlocking {
        val p = provider()
        assertTrue(p.connect().isSuccess)
        val before = p.layout("/$root/b1/p")
        val s = p.entry("/$root/b1/p/S")
        val outcome = try {
            TransferEngine(p).execute(TransferRequest("j", TransferOperation.MOVE, listOf(s), "/$root/b1/p/L/sub")) {
                ConflictDecision(ConflictAction.OVERWRITE)
            }.let { "errors=${it.errors} transferred=${it.filesTransferred}" }
        } catch (e: Exception) { "melempar: ${e.message}" }
        println("[SMB-IT] b1 hasil: $outcome")
        val after = p.layout("/$root/b1/p")
        println("[SMB-IT] b1 layout sebelum=${before.keys} sesudah=${after.keys}")
        assertEquals("layout identik: a.txt/big.bin tidak sempat pindah, tak ada S/sub/S", before, after)
        assertEquals("AAA", p.text("/$root/b1/p/S/a.txt"))
    }

    @Test
    fun r4LegitimateMoveMergeAndOverwriteStillWork() = runBlocking {
        val p = provider()
        assertTrue(p.connect().isSuccess)
        val result = TransferEngine(p).execute(
            TransferRequest("j", TransferOperation.MOVE, listOf(p.entry("/$root/mv3/P/S"), p.entry("/$root/mv3/P/f.txt")), "/$root/mv3/D")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }
        println("[SMB-IT] mv3 hasil: errors=${result.errors} transferred=${result.filesTransferred}")
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertEquals("NEW-AAA", p.text("/$root/mv3/D/S/a.txt"))
        assertEquals("NEW-BBB", p.text("/$root/mv3/D/S/sub/b.txt"))
        assertEquals("ZZ", p.text("/$root/mv3/D/S/z.txt"))
        assertEquals("FRESH", p.text("/$root/mv3/D/f.txt"))
        assertTrue(!p.exists("/$root/mv3/P/S"))
    }
}
