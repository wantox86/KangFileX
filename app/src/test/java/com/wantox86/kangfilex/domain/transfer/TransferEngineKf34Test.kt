package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.transfer.TransferEngineSambaAliasRound4Test.Samba
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException

/**
 * KF-34: sisa hardening alias SMB/Samba (backstop anak merge, existsStrict akar, pesan "tersisa", case-insensitive).
 * Memakai fake "Samba-like" dari [TransferEngineSambaAliasRound4Test].
 */
class TransferEngineKf34Test {

    private fun TestScope.engine(p: VfsProvider) =
        TransferEngine(p, ioDispatcher = StandardTestDispatcher(testScheduler))

    private suspend fun entry(p: VfsProvider, path: String): VfsFile =
        p.listFiles(path.substringBeforeLast('/').ifEmpty { "/" }).getOrThrow().first { it.name == path.substringAfterLast('/') }

    private val overwrite: suspend (ConflictInfo) -> ConflictDecision = { ConflictDecision(ConflictAction.OVERWRITE) }

    // ------------------------------------------------------------------ 1. backstop anak merge

    /**
     * P/S/{a.txt, c/a.txt}; D/S ada (folder biasa); D/S/c = alias Samba ke /P/S yang DISEMBUNYIKAN dari listing /D/S
     * tetapi `exists` true. Merge anak `c` menulis ke D/S/c/a.txt == P/S/a.txt (menimpa a.txt sumber).
     */
    private fun hiddenChildSeed() =
        Samba(mapOf("/D/S/c" to "/P/S"), withIds = true, hidden = setOf("/D/S/c")).apply {
            dir("/P"); dir("/P/S"); file("/P/S/a.txt", "ROOT-A"); dir("/P/S/c"); file("/P/S/c/a.txt", "C-A")
            dir("/D"); dir("/D/S"); file("/D/S/z.txt", "ZZ")
        }

    @Test
    fun mergeChildThatExistsButIsHiddenFromParentListingIsRefusedFailClosed() = runTest {
        for (op in listOf(TransferOperation.MOVE, TransferOperation.COPY)) {
            val p = hiddenChildSeed()
            val result = engine(p).execute(TransferRequest("j", op, listOf(entry(p, "/P/S")), "/D"), onConflict = overwrite)
            // MOVE: a.txt (anak lain, sah) sudah dipindah lebih dulu; yang penting c/ tak diproses dan tak ada tulisan ke sumber
            assertEquals("$op: a.txt tujuan = isi a.txt sumber asli, bukan hasil timpa", "ROOT-A", String(p.nodes["/D/S/a.txt"]!!))
            assertEquals("$op", "C-A", String(p.nodes["/P/S/c/a.txt"]!!))
            assertTrue("$op: folder sumber dipertahankan: ${p.nodes.keys}", p.nodes.containsKey("/P/S") && p.nodes.containsKey("/P/S/c"))
            assertTrue("$op: tak ada tulisan ke pohon sumber: ${p.writes}", p.writes.none { it.contains("/P/S") })
            assertTrue("$op: ${result.errors}", result.errors.any { it.contains("tak tampil di listing") && it.contains("'c'") })
        }
    }

    @Test
    fun mergeChildThatGenuinelyDoesNotExistStillWrites() = runTest {
        // tanpa alias sama sekali: D/S/c benar-benar tidak ada
        val clean = Samba(emptyMap(), withIds = true).apply {
            dir("/P"); dir("/P/S"); file("/P/S/a.txt", "ROOT-A"); dir("/P/S/c"); file("/P/S/c/a.txt", "C-A")
            dir("/D"); dir("/D/S"); file("/D/S/z.txt", "ZZ")
        }
        val result = engine(clean).execute(TransferRequest("j", TransferOperation.MOVE, listOf(entry(clean, "/P/S")), "/D"), onConflict = overwrite)
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertEquals("C-A", String(clean.nodes["/D/S/c/a.txt"]!!))
        assertEquals("ZZ", String(clean.nodes["/D/S/z.txt"]!!))
        assertFalse(clean.nodes.containsKey("/P/S"))
    }

    @Test
    fun mergeChildHiddenFromListingProceedsWhenCanonicalPathsProveItIsDifferent() = runTest {
        val base = Samba(emptyMap(), withIds = false).apply {
            dir("/P"); dir("/P/S"); file("/P/S/a.txt", "ROOT-A"); dir("/P/S/c"); file("/P/S/c/a.txt", "NEW")
            dir("/D"); dir("/D/S"); dir("/D/S/c"); file("/D/S/c/a.txt", "old")
        }
        // listing induk tak menampilkan c (quirk parser) tetapi provider bisa memberi path kanonis -> terbukti beda
        val canon = object : VfsProvider by base {
            override suspend fun listFiles(path: String): Result<List<VfsFile>> =
                base.listFiles(path).map { l -> if (path == "/D/S") l.filter { it.name != "c" } else l }
            override suspend fun canonicalPathOrNull(path: String): String? = path
        }
        val result = engine(canon).execute(TransferRequest("j", TransferOperation.COPY, listOf(entry(base, "/P/S")), "/D"), onConflict = overwrite)
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertEquals("NEW", String(base.nodes["/D/S/c/a.txt"]!!))
    }

    @Test
    fun mergeChildWhoseParentListingFailsIsRefusedFailClosed() = runTest {
        val base = Samba(emptyMap(), withIds = true).apply {
            dir("/P"); dir("/P/S"); dir("/P/S/c"); file("/P/S/c/a.txt", "NEW")
            dir("/D"); dir("/D/S"); dir("/D/S/c"); file("/D/S/c/a.txt", "old")
        }
        val flaky = object : VfsProvider by base {
            override suspend fun listFiles(path: String): Result<List<VfsFile>> =
                if (path == "/D/S") Result.failure(IOException("timeout")) else base.listFiles(path)
        }
        val result = engine(flaky).execute(TransferRequest("j", TransferOperation.COPY, listOf(entry(base, "/P/S")), "/D"), onConflict = overwrite)
        assertEquals("old", String(base.nodes["/D/S/c/a.txt"]!!))
        assertTrue(result.errors.toString(), result.errors.any { it.contains("tak tampil di listing") })
    }

    // ------------------------------------------------------------------ 2. existsStrict akar + pesan "tersisa"

    @Test
    fun networkErrorCheckingRootDestinationFailsClosedAndNeverCreatesOrDeletesIt() = runTest {
        val base = Samba(emptyMap(), withIds = false).apply { dir("/P"); file("/P/f.txt", "X"); dir("/D"); file("/D/old.txt", "keep") }
        // meniru provider nyata: exists() menelan galat dan menjawab "tidak ada" (fail-open)
        val flaky = object : VfsProvider by base {
            override suspend fun exists(path: String): Boolean = if (path == "/D") false else base.exists(path)
            override suspend fun existsStrict(path: String): Boolean {
                if (path == "/D") throw IOException("timeout")
                return base.exists(path)
            }
        }
        val before = base.layout()
        try {
            engine(flaky).execute(TransferRequest("j", TransferOperation.COPY, listOf(entry(base, "/P/f.txt")), "/D"), onConflict = overwrite)
            fail("harus gagal fail-closed")
        } catch (e: TransferException) {
            assertTrue(e.message!!, e.message!!.contains("galat jaringan"))
        }
        assertEquals(before, base.layout())
        assertTrue("tak ada penulisan/mkdir: ${base.writes}", base.writes.isEmpty())
    }

    private fun leftoverSeed() = Samba(mapOf("/p/L" to "/p/S"), withIds = false).apply {
        dir("/p"); dir("/p/S"); file("/p/S/a.txt", "AAA"); file("/p/S/big.bin", "BIGBIG")
        dir("/p/S/sub"); file("/p/S/sub/c.bin", "CCC")
    }

    @Test
    fun leftoverMessageClaimsEmptyOnlyWhenListingProvesIt() = runTest {
        val base = leftoverSeed()
        val noDelete = object : VfsProvider by base {
            override suspend fun delete(path: String, recursive: Boolean): Result<Unit> =
                if (!recursive && path.endsWith("/newroot")) Result.failure(IOException("EBUSY")) else base.delete(path, recursive)
        }
        val result = engine(noDelete).execute(
            TransferRequest("j", TransferOperation.MOVE, listOf(entry(base, "/p/S")), "/p/L/sub/newroot"), onConflict = overwrite
        )
        val msg = result.errors.single { it.contains("newroot") && it.contains("tersisa") }
        assertTrue(msg, msg.contains("tersisa (kosong)"))
        assertFalse(msg, msg.contains("perantara"))
    }

    @Test
    fun leftoverMessageDoesNotClaimEmptyWhenFolderHasContentOrCannotBeListed() = runTest {
        for (listingFails in listOf(false, true)) {
            val base = leftoverSeed()
            val odd = object : VfsProvider by base {
                override suspend fun delete(path: String, recursive: Boolean): Result<Unit> =
                    if (!recursive && path.endsWith("/newroot")) Result.failure(IOException("EBUSY")) else base.delete(path, recursive)
                override suspend fun listFiles(path: String): Result<List<VfsFile>> {
                    if (!path.endsWith("/newroot")) return base.listFiles(path)
                    if (listingFails) return Result.failure(IOException("timeout"))
                    return base.listFiles(path).map { it + VfsFile("x.txt", "$path/x.txt", false, 1L, 1L, "samba") }
                }
            }
            val result = engine(odd).execute(
                TransferRequest("j", TransferOperation.MOVE, listOf(entry(base, "/p/S")), "/p/L/sub/newroot"), onConflict = overwrite
            )
            val msg = result.errors.single { it.contains("newroot") && it.contains("tersisa") || it.contains("tidak bisa dibuang") }
            assertFalse("listingFails=$listingFails: jangan klaim kosong: $msg", msg.contains("(kosong)"))
            assertTrue(msg, if (listingFails) msg.contains("tak bisa diperiksa") else msg.contains("1 entri"))
        }
    }

    @Test
    fun intermediateFoldersCreatedByEngineAreReportedAndNotCalledEmptyLeftover() = runTest {
        val base = leftoverSeed()
        // createDirectory berlapis seperti mkdirs: folder perantara n1 ikut dibuat
        val mkdirs = object : VfsProvider by base {
            override suspend fun createDirectory(path: String): Result<Unit> {
                var cur = ""
                for (seg in path.trim('/').split('/')) { cur += "/$seg"; if (!base.exists(cur)) base.createDirectory(cur) }
                return Result.success(Unit)
            }
        }
        val removable = engine(mkdirs).execute(
            TransferRequest("j", TransferOperation.MOVE, listOf(entry(base, "/p/S")), "/p/L/sub/n1/n2"), onConflict = overwrite
        )
        assertTrue(removable.errors.toString(), removable.errors.any { it.contains("1 folder perantara") })
        assertTrue("sumber utuh", base.nodes.containsKey("/p/S/a.txt"))

        val base2 = leftoverSeed()
        val stuck = object : VfsProvider by base2 {
            override suspend fun createDirectory(path: String): Result<Unit> {
                var cur = ""
                for (seg in path.trim('/').split('/')) { cur += "/$seg"; if (!base2.exists(cur)) base2.createDirectory(cur) }
                return Result.success(Unit)
            }
            override suspend fun delete(path: String, recursive: Boolean): Result<Unit> =
                if (!recursive && path.endsWith("/n2")) Result.failure(IOException("EBUSY")) else base2.delete(path, recursive)
        }
        val r2 = engine(stuck).execute(
            TransferRequest("j", TransferOperation.MOVE, listOf(entry(base2, "/p/S")), "/p/L/sub/n1/n2"), onConflict = overwrite
        )
        val msg = r2.errors.single { it.contains("'n2'") && it.contains("tersisa") }
        assertTrue(msg, msg.contains("1 folder perantara"))
    }

    // ------------------------------------------------------------------ 3. case-insensitive

    private fun ciSeed(withIds: Boolean) = Samba(emptyMap(), withIds = withIds, ci = true).apply {
        dir("/a"); dir("/a/foo"); file("/a/foo/x.txt", "SRC-X"); file("/a/bar.txt", "BAR")
        dir("/b"); dir("/b/foo"); file("/b/foo/x.txt", "other!!"); file("/b/bar.txt", "other-bar!!")
    }

    @Test
    fun pasteOntoSameFolderDifferingOnlyInCaseIsRefusedWithClearMessage() = runTest {
        for (withIds in listOf(true, false)) {
            for (op in listOf(TransferOperation.COPY, TransferOperation.MOVE)) {
                val p = ciSeed(withIds)
                val before = p.layout()
                val result = engine(p).execute(
                    TransferRequest("j", op, listOf(entry(p, "/a/foo"), entry(p, "/a/bar.txt")), "/A"), onConflict = overwrite
                )
                assertEquals("withIds=$withIds $op: tak ada yang berubah", before, p.layout())
                assertTrue("tak ada tulisan: ${p.writes}", p.writes.isEmpty())
                assertEquals(0, result.filesTransferred)
                assertEquals(result.errors.toString(), 2, result.errors.count { it.contains("beda huruf besar/kecil") })
                assertTrue(result.errors.none { it.contains("alias") })
            }
        }
    }

    @Test
    fun overwriteIntoDifferentFolderOnCaseInsensitiveServerStillWorks() = runTest {
        for (withIds in listOf(true, false)) {
            val p = ciSeed(withIds)
            val result = engine(p).execute(
                TransferRequest("j", TransferOperation.COPY, listOf(entry(p, "/a/foo"), entry(p, "/a/bar.txt")), "/B"), onConflict = overwrite
            )
            assertTrue("withIds=$withIds ${result.errors}", result.errors.isEmpty())
            assertEquals("SRC-X", String(p.nodes["/b/foo/x.txt"]!!))
            assertEquals("BAR", String(p.nodes["/b/bar.txt"]!!))
        }
    }

    @Test
    fun caseSensitiveProviderTreatsCaseDifferingFoldersAsDistinct() = runTest {
        val p = Samba(emptyMap(), withIds = true, ci = false).apply {
            dir("/a"); dir("/a/foo"); file("/a/foo/x.txt", "SRC-X")
            dir("/A"); dir("/A/foo"); file("/A/foo/x.txt", "other!!")
        }
        val result = engine(p).execute(TransferRequest("j", TransferOperation.COPY, listOf(entry(p, "/a/foo")), "/A"), onConflict = overwrite)
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertEquals("SRC-X", String(p.nodes["/A/foo/x.txt"]!!))
    }

    // ------------------------------------------------------------------ Ronde fix 2: false positive case-insensitive

    /** Listing sumber menampilkan nama berhuruf campur ('Docs'), listing tujuan 'docs' (kunci fake selalu huruf kecil). */
    private fun cased(base: Samba, parent: String, renames: Map<String, String>) = object : VfsProvider by base {
        override suspend fun listFiles(path: String): Result<List<VfsFile>> =
            base.listFiles(path).map { l ->
                if (path.lowercase() != parent) l
                else l.map { f -> renames[f.name]?.let { f.copy(name = it, path = f.path.removeSuffix(f.name) + it) } ?: f }
            }
    }

    @Test
    fun mergeChildDifferingOnlyInCaseFromVisibleDestChildOnCaseInsensitiveServerWorks() = runTest {
        for (op in listOf(TransferOperation.COPY, TransferOperation.MOVE)) {
            val base = Samba(emptyMap(), withIds = true, ci = true).apply {
                dir("/p"); dir("/p/s"); dir("/p/s/docs"); file("/p/s/docs/a.txt", "NEW")
                dir("/p/s/pics"); file("/p/s/pics/b.txt", "NEW-B")
                dir("/d"); dir("/d/s"); dir("/d/s/docs"); file("/d/s/docs/a.txt", "old"); file("/d/s/docs/keep.txt", "KEEP")
                dir("/d/s/pics"); file("/d/s/pics/b.txt", "old-b")
            }
            val p = cased(base, "/p/s", mapOf("docs" to "Docs", "pics" to "PICS"))
            val result = engine(p).execute(TransferRequest("j", op, listOf(entry(p, "/p/s")), "/d"), onConflict = overwrite)
            assertTrue("$op: ${result.errors}", result.errors.isEmpty())
            assertEquals("NEW", String(base.nodes["/d/s/docs/a.txt"]!!))
            assertEquals("KEEP", String(base.nodes["/d/s/docs/keep.txt"]!!))
            assertEquals("NEW-B", String(base.nodes["/d/s/pics/b.txt"]!!))
            if (op == TransferOperation.MOVE) assertFalse(base.nodes.containsKey("/p/s"))
        }
    }

    @Test
    fun hiddenAliasChildStillRefusedOnCaseInsensitiveServer() = runTest {
        val p = Samba(mapOf("/d/s/c" to "/p/s"), withIds = true, ci = true, hidden = setOf("/d/s/c")).apply {
            dir("/p"); dir("/p/s"); file("/p/s/a.txt", "ROOT-A"); dir("/p/s/c"); file("/p/s/c/a.txt", "C-A")
            dir("/d"); dir("/d/s"); file("/d/s/z.txt", "ZZ")
        }
        val result = engine(p).execute(TransferRequest("j", TransferOperation.COPY, listOf(entry(p, "/p/s")), "/d"), onConflict = overwrite)
        assertEquals("ROOT-A", String(p.nodes["/p/s/a.txt"]!!))
        assertTrue(p.writes.none { it.contains("/p/s") })
        assertTrue(result.errors.toString(), result.errors.any { it.contains("tak tampil di listing") })
    }
}
