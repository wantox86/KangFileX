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
 * ```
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
}
