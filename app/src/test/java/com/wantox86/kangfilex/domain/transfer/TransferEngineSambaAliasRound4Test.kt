package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Ronde fix 4: server yang menyelesaikan symlink di sisi server tanpa path kanonis (Samba/SMB, FTP).
 * Fake "Samba-like": alias (`L -> P`) tampil sebagai folder biasa; FileId = nomor node nyata (bila [withIds]),
 * `canonicalPathOrNull` = null, rename ke dalam diri ditolak server, menulis lewat alias menulis ke target.
 * Dipakai untuk MAJOR-2 (OVERWRITE/merge ke alias induk) dan B-1 (pemeriksaan menyeluruh sebelum menulis).
 */
class TransferEngineSambaAliasRound4Test {

    internal class Samba(
        val aliases: Map<String, String>,
        val withIds: Boolean,
        /** Meniru SMB case-insensitive: path diselesaikan dalam huruf kecil (kunci node HARUS huruf kecil). */
        val ci: Boolean = false,
        /** Path alias yang disembunyikan dari listing induk (symlink tak terlihat parser) tetapi `exists` true. */
        val hidden: Set<String> = emptySet()
    ) : VfsProvider {
        override val providerId = "samba"
        override val caseInsensitive: Boolean get() = ci
        val nodes = linkedMapOf<String, ByteArray?>("/" to null)
        private val idOf = HashMap<String, Long>()
        private var nextId = 100L
        val writes = mutableListOf<String>()

        fun dir(p: String) { nodes[p] = null; idOf.getOrPut(p) { nextId++ } }
        fun file(p: String, text: String) { nodes[p] = text.toByteArray(); idOf.getOrPut(p) { nextId++ } }

        fun real(path: String): String {
            val n0 = path.trimEnd('/').ifEmpty { "/" }
            val n = if (ci) n0.lowercase() else n0
            for ((a, r) in aliases) {
                if (n == a) return r
                if (n.startsWith("$a/")) return r + n.removePrefix(a)
            }
            return n
        }

        private fun vf(path: String, isDir: Boolean, data: ByteArray?): VfsFile {
            val r = real(path)
            return VfsFile(
                path.substringAfterLast('/'), path, isDir, data?.size?.toLong() ?: 0L, if (isDir) 0L else 1_000L, providerId,
                fileId = if (withIds) idOf[r] ?: 0L else 0L
            )
        }

        override suspend fun connect() = Result.success(Unit)
        override suspend fun disconnect() = Unit
        override suspend fun isConnected() = true
        override suspend fun listFiles(path: String): Result<List<VfsFile>> {
            val r = real(path)
            if (r != "/" && !nodes.containsKey(r)) return Result.failure(FileNotFoundException(path))
            val prefix = if (r == "/") "/" else "$r/"
            val shown = if (path == "/") "" else path.trimEnd('/')
            val here = nodes.entries
                .filter { it.key != "/" && it.key.startsWith(prefix) && !it.key.removePrefix(prefix).contains('/') }
                .map { (k, v) -> vf("$shown/${k.removePrefix(prefix)}", v == null, v) }
            val parent = if (path == "/") "/" else path.trimEnd('/')
            val aliasEntries = aliases.keys
                .filter { it !in hidden }
                .filter { it.substringBeforeLast('/').ifEmpty { "/" } == parent }
                .map { vf("$shown/${it.substringAfterLast('/')}", true, null) }
            return Result.success(here + aliasEntries)
        }
        override suspend fun openInputStream(path: String): InputStream =
            ByteArrayInputStream(nodes[real(path)] ?: throw FileNotFoundException(path))
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream {
            val r = real(path)
            writes += r
            // meniru truncate saat dibuka (overwrite)
            nodes[r] = ByteArray(0)
            idOf.getOrPut(r) { nextId++ }
            return object : ByteArrayOutputStream() {
                override fun close() { super.close(); nodes[r] = toByteArray() }
            }
        }
        override suspend fun createDirectory(path: String): Result<Unit> {
            dir(real(path)); writes += "mkdir ${real(path)}"; return Result.success(Unit)
        }
        override suspend fun delete(path: String, recursive: Boolean): Result<Unit> {
            val r = real(path)
            nodes.keys.filter { it == r || it.startsWith("$r/") }.forEach { nodes.remove(it) }
            return Result.success(Unit)
        }
        override suspend fun rename(oldPath: String, newPath: String): Result<Unit> {
            val o = real(oldPath)
            val n = real(newPath)
            if (n == o || n.startsWith("$o/")) return Result.failure(IOException("EINVAL"))
            val moving = nodes.keys.filter { it == o || it.startsWith("$o/") }
            moving.forEach { k -> nodes[n + k.removePrefix(o)] = nodes.remove(k) }
            return Result.success(Unit)
        }
        override suspend fun exists(path: String) = real(path).let { it == "/" || nodes.containsKey(it) }
        override suspend fun canonicalPathOrNull(path: String): String? = null

        fun layout(): Map<String, String?> = nodes.mapValues { it.value?.let(::String) }.toSortedMap()
    }

    private fun TestScope.engine(p: VfsProvider) =
        TransferEngine(p, ioDispatcher = StandardTestDispatcher(testScheduler))

    private suspend fun dirOf(p: Samba, path: String) = p.listFiles(path.substringBeforeLast('/').ifEmpty { "/" })
    private suspend fun entry(p: Samba, path: String): VfsFile =
        dirOf(p, path).getOrThrow().first { it.path == path || it.name == path.substringAfterLast('/') }

    // ------------------------------------------------------------------ MAJOR-2

    private fun majorTwoSeed(withIds: Boolean) = Samba(mapOf("/L" to "/P"), withIds).apply {
        dir("/P"); dir("/P/S"); file("/P/S/a.txt", "AAA"); dir("/P/S/sub"); file("/P/S/sub/b.txt", "BBB")
    }

    @Test
    fun overwriteMoveOfFolderOntoItsOwnParentAliasIsRefusedWithoutWriting() = runTest {
        for (withIds in listOf(true, false)) {
            val p = majorTwoSeed(withIds)
            val before = p.layout()
            val src = entry(p, "/P/S")
            val result = engine(p).execute(
                TransferRequest("j", TransferOperation.MOVE, listOf(src), "/L")
            ) { ConflictDecision(ConflictAction.OVERWRITE) }

            assertEquals("withIds=$withIds: isi sumber utuh", before, p.layout())
            assertTrue("withIds=$withIds: ${result.errors}", result.errors.any { it.contains("Tidak bisa menimpa") && it.contains("alias") })
            assertTrue("withIds=$withIds: tak ada penulisan: ${p.writes}", p.writes.isEmpty())
            assertEquals(0, result.filesTransferred)
        }
    }

    @Test
    fun overwriteCopyOfFolderOntoItsOwnParentAliasIsRefusedWithoutWriting() = runTest {
        val p = majorTwoSeed(true)
        val before = p.layout()
        val result = engine(p).execute(
            TransferRequest("j", TransferOperation.COPY, listOf(entry(p, "/P/S")), "/L")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }
        assertEquals(before, p.layout())
        assertTrue(result.errors.isNotEmpty())
    }

    @Test
    fun overwriteSingleFileOntoItselfThroughAliasIsRefusedNotTruncated() = runTest {
        for (withIds in listOf(true, false)) {
            // L -> /P/S ; pindahkan /P/S/a.txt ke /L : tujuan /L/a.txt == sumber
            val p = Samba(mapOf("/L" to "/P/S"), withIds).apply { dir("/P"); dir("/P/S"); file("/P/S/a.txt", "AAA") }
            val before = p.layout()
            val result = engine(p).execute(
                TransferRequest("j", TransferOperation.MOVE, listOf(entry(p, "/P/S/a.txt")), "/L")
            ) { ConflictDecision(ConflictAction.OVERWRITE) }
            assertEquals("withIds=$withIds: file tidak ter-truncate/hilang", before, p.layout())
            assertEquals("AAA", String(p.nodes["/P/S/a.txt"]!!))
            assertTrue(result.errors.toString(), result.errors.any { it.contains("Tidak bisa menimpa") })
            assertTrue("tak ada penulisan: ${p.writes}", p.writes.isEmpty())
        }
    }

    @Test
    fun legitimateOverwriteOfDifferentFileAndMergeOfDifferentFolderStillWork() = runTest {
        for (withIds in listOf(true, false)) {
            val p = Samba(mapOf("/L" to "/P"), withIds).apply {
                dir("/P"); dir("/P/S"); file("/P/S/a.txt", "NEW-AAA"); dir("/P/S/sub"); file("/P/S/sub/b.txt", "NEW-BBB")
                dir("/D"); dir("/D/S"); file("/D/S/a.txt", "old"); file("/D/S/z.txt", "ZZ")
                file("/P/f.txt", "FRESH"); file("/D/f.txt", "stale!!")
            }
            val result = engine(p).execute(
                TransferRequest("j", TransferOperation.MOVE, listOf(entry(p, "/P/S"), entry(p, "/P/f.txt")), "/D")
            ) { ConflictDecision(ConflictAction.OVERWRITE) }
            assertTrue("withIds=$withIds: ${result.errors}", result.errors.isEmpty())
            assertEquals("NEW-AAA", String(p.nodes["/D/S/a.txt"]!!))
            assertEquals("NEW-BBB", String(p.nodes["/D/S/sub/b.txt"]!!))
            assertEquals("ZZ", String(p.nodes["/D/S/z.txt"]!!))
            assertEquals("FRESH", String(p.nodes["/D/f.txt"]!!))
            assertFalse("sumber dihapus setelah pindah sah", p.nodes.containsKey("/P/S"))
        }
    }

    // ------------------------------------------------------------------ B-1

    private fun bOneSeed(withIds: Boolean) = Samba(mapOf("/p/L" to "/p/S"), withIds).apply {
        dir("/p"); dir("/p/S"); file("/p/S/a.txt", "AAA"); file("/p/S/big.bin", "BIGBIG")
        dir("/p/S/sub"); file("/p/S/sub/c.bin", "CCC")
    }

    @Test
    fun moveFolderIntoAliasOfItsOwnSubfolderIsRejectedBeforeAnyWriteWhenFileIdsKnown() = runTest {
        val p = bOneSeed(withIds = true)
        val before = p.layout()
        try {
            engine(p).execute(TransferRequest("j", TransferOperation.MOVE, listOf(entry(p, "/p/S")), "/p/L/sub")) {
                ConflictDecision(ConflictAction.OVERWRITE)
            }
            fail("harus ditolak")
        } catch (e: TransferException) {
            assertTrue(e.message!!, e.message!!.contains("tidak ada data yang diubah"))
        }
        assertEquals("layout identik: tak ada file yang pindah", before, p.layout())
        assertTrue("tak ada penulisan sama sekali: ${p.writes}", p.writes.isEmpty())
    }

    @Test
    fun moveFolderIntoAliasOfItsOwnSubfolderIsStoppedBeforeAnyFileMovesWithoutFileIds() = runTest {
        val p = bOneSeed(withIds = false)
        val before = p.layout()
        val result = engine(p).execute(TransferRequest("j", TransferOperation.MOVE, listOf(entry(p, "/p/S")), "/p/L/sub")) {
            ConflictDecision(ConflictAction.OVERWRITE)
        }
        assertEquals("a.txt/big.bin tidak sempat pindah; folder kosong dibuang", before, p.layout())
        assertEquals(0, result.filesTransferred)
        val msg = result.errors.single()
        assertTrue(msg, msg.contains("belum ada file yang ditulis"))
        assertFalse("pesan tak boleh lagi mengklaim 'Tidak ada data yang diubah'", msg.contains("Tidak ada data yang diubah"))
    }

    @Test
    fun moveFolderIntoAliasOfItsOwnChildFolderIsRejectedBeforeAnyWrite() = runTest {
        // L -> /S/C ; pindahkan S ke L (salinan akan jatuh di S/C/S)
        for (withIds in listOf(true, false)) {
            val p = Samba(mapOf("/L" to "/S/C"), withIds).apply {
                dir("/S"); file("/S/a.txt", "AAA"); dir("/S/C"); file("/S/C/c.txt", "CCC")
            }
            val before = p.layout()
            val outcome = runCatching {
                engine(p).execute(TransferRequest("j", TransferOperation.MOVE, listOf(entry(p, "/S")), "/L")) {
                    ConflictDecision(ConflictAction.OVERWRITE)
                }
            }
            assertEquals("withIds=$withIds", before, p.layout())
            val r = outcome.getOrNull()
            assertTrue("withIds=$withIds: harus ada penolakan", outcome.isFailure || r!!.errors.isNotEmpty())
        }
    }

    @Test
    fun legitimateMoveToOrdinaryFolderStillWorksWithAndWithoutIds() = runTest {
        for (withIds in listOf(true, false)) {
            val p = bOneSeed(withIds).apply { dir("/D") }
            val result = engine(p).execute(TransferRequest("j", TransferOperation.MOVE, listOf(entry(p, "/p/S")), "/D")) {
                ConflictDecision(ConflictAction.OVERWRITE)
            }
            assertTrue(result.errors.toString(), result.errors.isEmpty())
            assertEquals("CCC", String(p.nodes["/D/S/sub/c.bin"]!!))
            assertFalse(p.nodes.containsKey("/p/S"))
        }
    }

    @Test
    fun copyWithMergeSlowPathStillWorksAndSourceDeletedAfterMoveMergeIntoNewFolder() = runTest {
        // jalur copy+delete (bukan rename): tujuan baru yang belum ada komponennya
        for (withIds in listOf(true, false)) {
            val p = bOneSeed(withIds).apply { dir("/D"); dir("/D/S") }
            val result = engine(p).execute(TransferRequest("j", TransferOperation.MOVE, listOf(entry(p, "/p/S")), "/D/new/deeper")) {
                ConflictDecision(ConflictAction.OVERWRITE)
            }
            assertTrue("withIds=$withIds ${result.errors}", result.errors.isEmpty())
            assertEquals("AAA", String(p.nodes["/D/new/deeper/S/a.txt"]!!))
            assertFalse(p.nodes.containsKey("/p/S"))
        }
    }

    // ------------------------------------------------------------------ MINOR

    @Test
    fun networkErrorWhileProbingMissingDestinationComponentIsUnverifiedNotSafe() = runTest {
        val base = bOneSeed(withIds = false)
        val flaky = object : VfsProvider by base {
            override suspend fun listFiles(path: String): Result<List<VfsFile>> =
                base.listFiles(path).map { l -> l.filter { it.name != "ghost" } }
            override suspend fun existsStrict(path: String): Boolean {
                if (path.endsWith("ghost")) throw IOException("timeout")
                return base.exists(path)
            }
            override suspend fun canonicalPathOrNull(path: String): String? = null
        }
        try {
            engine(flaky).execute(TransferRequest("j", TransferOperation.MOVE, listOf(entry(base, "/p/S")), "/ghost/x")) {
                ConflictDecision(ConflictAction.OVERWRITE)
            }
            fail("harus ditolak (galat jaringan = tak terverifikasi)")
        } catch (e: TransferException) {
            assertTrue(e.message!!, e.message!!.contains("galat jaringan"))
        }
        assertTrue(base.nodes.containsKey("/p/S/a.txt"))
        assertTrue(base.writes.isEmpty())
    }

    @Test
    fun failureToRemoveEmptyDestFolderIsReportedHonestly() = runTest {
        val base = bOneSeed(withIds = false)
        val noDelete = object : VfsProvider by base {
            override suspend fun delete(path: String, recursive: Boolean): Result<Unit> =
                if (!recursive && path.endsWith("/sub/S")) Result.failure(IOException("EBUSY")) else base.delete(path, recursive)
        }
        val result = engine(noDelete).execute(TransferRequest("j", TransferOperation.MOVE, listOf(entry(base, "/p/S")), "/p/L/sub")) {
            ConflictDecision(ConflictAction.OVERWRITE)
        }
        val msg = result.errors.single()
        assertTrue(msg, msg.contains("tersisa di tujuan"))
        assertTrue(base.nodes.containsKey("/p/S/a.txt"))
    }

    // ------------------------------------------------------------------ Ronde 5

    /** M-1: `D/S` adalah alias Samba ke SUBFOLDER sumber (`P/S/sub`); MOVE `P/S` ke `D` + OVERWRITE harus ditolak. */
    private fun mOneSeed() = Samba(mapOf("/D/S" to "/P/S/sub"), withIds = true).apply {
        dir("/P"); dir("/P/S"); file("/P/S/a.txt", "AAA"); dir("/P/S/sub"); file("/P/S/sub/a.txt", "SUB-A"); dir("/D")
    }

    @Test
    fun overwriteMoveOntoAliasOfSourceSubfolderIsRefusedWithoutWriting() = runTest {
        for (op in listOf(TransferOperation.MOVE, TransferOperation.COPY)) {
            val p = mOneSeed()
            val before = p.layout()
            val result = engine(p).execute(TransferRequest("j", op, listOf(entry(p, "/P/S")), "/D")) {
                ConflictDecision(ConflictAction.OVERWRITE)
            }
            assertEquals("$op: tak ada yang berubah (a.txt tak tertimpa, S tak terhapus)", before, p.layout())
            assertTrue("$op: tak ada penulisan: ${p.writes}", p.writes.isEmpty())
            assertEquals(0, result.filesTransferred)
            val msg = result.errors.single()
            assertTrue(msg, msg.contains("Tidak bisa menimpa") && msg.contains("alias"))
            assertTrue("pesan cukup singkat: ${msg.length}", msg.length <= 200)
        }
    }

    @Test
    fun nonUniqueFileIdsAreRejectedWithClearMessageNotSilentlyMerged() = runTest {
        val base = Samba(emptyMap(), withIds = true).apply {
            dir("/P"); dir("/P/S"); file("/P/S/a.txt", "AAA")
            dir("/D"); dir("/D/S"); file("/D/S/a.txt", "old")
        }
        // Server dengan FileId konstan (tak unik): semua folder tampak berIdentitas sama.
        val constant = object : VfsProvider by base {
            override suspend fun listFiles(path: String): Result<List<VfsFile>> =
                base.listFiles(path).map { l -> l.map { if (it.isDirectory) it.copy(fileId = 7L) else it } }
        }
        val src = constant.listFiles("/P").getOrThrow().first { it.name == "S" }
        val result = engine(constant).execute(TransferRequest("j", TransferOperation.COPY, listOf(src), "/D")) {
            ConflictDecision(ConflictAction.OVERWRITE)
        }
        assertEquals("old", String(base.nodes["/D/S/a.txt"]!!))
        assertTrue(base.writes.isEmpty())
        assertTrue(result.errors.toString(), result.errors.single().contains("FileId tak unik"))
    }

    @Test
    fun legitimateOverwriteStillWorksWhenDestFolderIdIsOutsideSourceTree() = runTest {
        val p = Samba(mapOf("/D/X" to "/Q/real"), withIds = true).apply {
            dir("/P"); dir("/P/S"); file("/P/S/a.txt", "NEW"); dir("/Q"); dir("/Q/real"); file("/Q/real/a.txt", "old"); dir("/D")
            dir("/P/X"); file("/P/X/a.txt", "NEW-X")
        }
        // /D/X adalah alias ke folder di LUAR pohon sumber: merge sah.
        val result = engine(p).execute(TransferRequest("j", TransferOperation.MOVE, listOf(entry(p, "/P/X")), "/D")) {
            ConflictDecision(ConflictAction.OVERWRITE)
        }
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertEquals("NEW-X", String(p.nodes["/Q/real/a.txt"]!!))
    }

    @Test
    fun networkErrorCheckingTopLevelDestinationFailsClosedWithoutWriting() = runTest {
        val base = Samba(emptyMap(), withIds = false).apply {
            dir("/P"); file("/P/f.txt", "FRESH"); dir("/D"); file("/D/f.txt", "stale")
        }
        val flaky = object : VfsProvider by base {
            override suspend fun existsStrict(path: String): Boolean {
                if (path == "/D/f.txt") throw IOException("timeout")
                return base.exists(path)
            }
        }
        val before = base.layout()
        val result = engine(flaky).execute(TransferRequest("j", TransferOperation.COPY, listOf(entry(base, "/P/f.txt")), "/D")) {
            ConflictDecision(ConflictAction.OVERWRITE)
        }
        assertEquals(before, base.layout())
        assertTrue(base.writes.isEmpty())
        assertEquals(0, result.filesTransferred)
        assertTrue(result.errors.toString(), result.errors.single().contains("galat jaringan"))
    }

    @Test
    fun rescanRejectionAlsoRemovesRootDestFolderCreatedByEngine() = runTest {
        // Tujuan akar baru di dalam sumber lewat alias (/p/L/sub/newroot = /p/S/sub/newroot), tanpa FileId.
        val p = bOneSeed(withIds = false)
        val before = p.layout()
        val result = engine(p).execute(
            TransferRequest("j", TransferOperation.MOVE, listOf(entry(p, "/p/S")), "/p/L/sub/newroot")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }
        assertEquals("folder akar baru juga dibuang", before, p.layout())
        assertEquals(0, result.filesTransferred)
        assertTrue(result.errors.toString(), result.errors.none { it.contains("tersisa") })
    }

    @Test
    fun rescanRejectionReportsLeftoverRootFolderWhenItCannotBeRemoved() = runTest {
        val base = bOneSeed(withIds = false)
        val noDelete = object : VfsProvider by base {
            override suspend fun delete(path: String, recursive: Boolean): Result<Unit> =
                if (!recursive && path.endsWith("/newroot")) Result.failure(IOException("EBUSY")) else base.delete(path, recursive)
        }
        val result = engine(noDelete).execute(
            TransferRequest("j", TransferOperation.MOVE, listOf(entry(base, "/p/S")), "/p/L/sub/newroot")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }
        assertTrue(result.errors.toString(), result.errors.any { it.contains("newroot") && it.contains("tersisa") })
        assertTrue(base.nodes.containsKey("/p/S/a.txt"))
    }
}
