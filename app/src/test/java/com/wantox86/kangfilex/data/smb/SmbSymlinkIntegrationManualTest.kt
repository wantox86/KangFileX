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
 * ROOT/m1m|m1c/P/S/{a.txt="AAA",sub/a.txt="SUB-A"}  ROOT/m1m|m1c/D/S -> ../P/S/sub     (KF-34 M-1: alias ke SUBFOLDER sumber; MOVE / COPY)
 * ROOT/m3root/P/S/{a.txt="ROOT-A",c/a.txt="C-A"}  D/S/z.txt  D/S/c -> ../../P/S           (KF-34: anak merge = alias ke root sumber)
 * ROOT/m3self/(sama)                                          D/S/c -> ../../P/S/c         (KF-34: anak merge = alias ke anak sumber sendiri)
 * ROOT/m4/P/S/{a.txt,c/a.txt}  ROOT/m4/D/S/{z.txt,c/{a.txt(lama),keep.txt}}               (KF-34 sanity: merge anak sah)
 * ROOT/cm/P/S/{Docs/a.txt,Pics/b.txt}  ROOT/cm/D/S/{docs/{a.txt,keep.txt},pics/b.txt}        (KF-34 ronde 2: merge anak beda huruf)
 * ROOT/cs1/dir/{foo/x.txt,f.txt}                                                         (KF-34: paste beda huruf besar/kecil: dir vs DIR)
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

    // ------------------------------------------------------------------ KF-34

    private fun fid(f: VfsFile) = "id=${f.fileId}(known=${f.hasKnownFileId}) dir=${f.isDirectory} sym=${f.isSymlink}"

    private suspend fun runEngine(p: SmbVfsProvider, op: TransferOperation, src: VfsFile, dest: String, tag: String): String {
        val outcome = try {
            TransferEngine(p).execute(TransferRequest("j", op, listOf(src), dest)) {
                println("[SMB-IT] $tag konflik: src ${fid(it.sourceFile)} existing=${it.existingDest?.let(::fid)}")
                ConflictDecision(ConflictAction.OVERWRITE)
            }.let { "errors=${it.errors} transferred=${it.filesTransferred}" }
        } catch (e: Exception) { "melempar: ${e.message}" }
        println("[SMB-IT] $tag hasil $op: $outcome")
        return outcome
    }

    /** M-1 NYATA: D/S adalah symlink Samba ke SUBFOLDER sumber (P/S/sub). MOVE/COPY P/S ke D + OVERWRITE harus ditolak. */
    private fun m1(op: TransferOperation, dir: String) = runBlocking {
        val p = provider()
        assertTrue(p.connect().isSuccess)
        val s = p.entry("/$root/$dir/P/S")
        val alias = p.entry("/$root/$dir/D/S")
        val sub = p.entry("/$root/$dir/P/S/sub")
        println("[SMB-IT] $dir S: ${fid(s)} | D/S(alias): ${fid(alias)} | P/S/sub: ${fid(sub)} | alias.id==sub.id? ${alias.fileId == sub.fileId}")
        val before = p.layout("/$root/$dir")
        val outcome = runEngine(p, op, s, "/$root/$dir/D", "$dir")
        assertEquals("tak ada yang berubah (a.txt tak tertimpa, P/S tak terhapus)", before, p.layout("/$root/$dir"))
        assertEquals("AAA", p.text("/$root/$dir/P/S/a.txt"))
        assertEquals("SUB-A", p.text("/$root/$dir/P/S/sub/a.txt"))
        assertTrue("harus ditolak: $outcome", outcome.contains("Tidak bisa menimpa"))
    }

    @Test
    fun kf34M1MoveOverwriteOntoAliasOfSourceSubfolderIsRefused() = m1(TransferOperation.MOVE, "m1m")

    @Test
    fun kf34M1CopyOverwriteOntoAliasOfSourceSubfolderIsRefused() = m1(TransferOperation.COPY, "m1c")

    /** Anak merge berupa alias TERLIHAT ke root sumber / ke anak sumber sendiri: ditolak (M-1 per tingkat). */
    private fun childAlias(dir: String, op: TransferOperation) = runBlocking {
        val p = provider()
        assertTrue(p.connect().isSuccess)
        val s = p.entry("/$root/$dir/P/S")
        val c = p.entry("/$root/$dir/D/S/c")
        println("[SMB-IT] $dir S: ${fid(s)} | D/S/c(alias): ${fid(c)}")
        val outcome = runEngine(p, op, s, "/$root/$dir/D", dir)
        // MOVE: a.txt (anak sah) sudah dipindah ke D/S lebih dulu; COPY: masih di sumber. Isi harus tetap ROOT-A (tak tertimpa C-A).
        val aPath = if (p.exists("/$root/$dir/P/S/a.txt")) "/$root/$dir/P/S/a.txt" else "/$root/$dir/D/S/a.txt"
        assertEquals("a.txt tak tertimpa isi c/a.txt", "ROOT-A", p.text(aPath))
        assertEquals("c/a.txt tak ter-truncate", "C-A", p.text("/$root/$dir/P/S/c/a.txt"))
        assertTrue("anak c harus ditolak: $outcome", outcome.contains("Tidak bisa menimpa") && outcome.contains("'c'"))
        assertTrue("sumber tak dihapus", p.exists("/$root/$dir/P/S/c/a.txt"))
    }

    @Test
    fun kf34ChildMergeThroughVisibleAliasToSourceRootIsRefused() = childAlias("m3root", TransferOperation.MOVE)

    @Test
    fun kf34ChildMergeThroughVisibleAliasToOwnChildIsRefused() = childAlias("m3self", TransferOperation.COPY)

    @Test
    fun kf34LegitimateChildMergeStillWorks() = runBlocking {
        val p = provider()
        assertTrue(p.connect().isSuccess)
        val outcome = runEngine(p, TransferOperation.MOVE, p.entry("/$root/m4/P/S"), "/$root/m4/D", "m4")
        assertEquals("errors=[] transferred=2", outcome)
        assertEquals("NEW-A", p.text("/$root/m4/D/S/a.txt"))
        assertEquals("NEW-CA", p.text("/$root/m4/D/S/c/a.txt"))
        assertEquals("ZZ", p.text("/$root/m4/D/S/z.txt"))
        assertEquals("KEEP", p.text("/$root/m4/D/S/c/keep.txt"))
        assertTrue(!p.exists("/$root/m4/P/S"))
    }

    /** Samba case-insensitive: paste ke folder yang sama dengan huruf beda ditolak dengan pesan jelas, data utuh. */
    @Test
    fun kf34PasteOntoSameFolderDifferingOnlyInCaseIsRefusedClearly() = runBlocking {
        val p = provider()
        assertTrue(p.connect().isSuccess)
        for ((name, op) in listOf("foo" to TransferOperation.COPY, "f.txt" to TransferOperation.MOVE)) {
            val outcome = runEngine(p, op, p.entry("/$root/cs1/dir/$name"), "/$root/cs1/DIR", "cs1-$name")
            assertTrue("pesan jelas: $outcome", outcome.contains("beda huruf besar/kecil"))
        }
        assertEquals("X", p.text("/$root/cs1/dir/foo/x.txt"))
        assertEquals("F", p.text("/$root/cs1/dir/f.txt"))
    }

    /** Ronde fix 2: anak sumber 'Docs'/'Pics' vs tujuan 'docs'/'pics' (Samba case-insensitive) HARUS merge sah, bukan ditolak. */
    @Test
    fun kf34MergeChildDifferingOnlyInCaseFromDestChildWorks() = runBlocking {
        val p = provider()
        assertTrue(p.connect().isSuccess)
        val outcome = runEngine(p, TransferOperation.MOVE, p.entry("/$root/cm/P/S"), "/$root/cm/D", "cm")
        assertTrue(outcome, outcome.startsWith("errors=[]"))
        assertEquals("NEW-A", p.text("/$root/cm/D/S/docs/a.txt"))
        assertEquals("KEEP", p.text("/$root/cm/D/S/docs/keep.txt"))
        assertEquals("NEW-B", p.text("/$root/cm/D/S/pics/b.txt"))
        assertTrue(!p.exists("/$root/cm/P/S"))
    }
}
