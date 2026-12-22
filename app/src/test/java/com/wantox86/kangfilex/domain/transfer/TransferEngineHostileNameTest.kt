package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.data.local.LocalVfsProvider
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.vfs.EntryNames
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/** Nama entri dari provider yang tak dipercaya (server jahat) tidak boleh menulis di luar folder tujuan. */
class TransferEngineHostileNameTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Sumber dengan daftar entri hostile; isi file selalu "x". */
    private class HostileSource(private val children: Map<String, List<VfsFile>> = emptyMap()) : VfsProvider {
        override val providerId = "evil"
        val deleted = mutableListOf<String>()
        override suspend fun connect() = Result.success(Unit)
        override suspend fun disconnect() = Unit
        override suspend fun isConnected() = true
        override suspend fun listFiles(path: String) = Result.success(children[path].orEmpty())
        override suspend fun openInputStream(path: String): InputStream = ByteArrayInputStream("x".toByteArray())
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream = ByteArrayOutputStream()
        override suspend fun createDirectory(path: String) = Result.success(Unit)
        override suspend fun delete(path: String, recursive: Boolean): Result<Unit> {
            deleted.add(path); return Result.success(Unit)
        }
        override suspend fun rename(oldPath: String, newPath: String) = Result.success(Unit)
        override suspend fun exists(path: String) = true
    }

    private fun vf(name: String, dir: Boolean = false) =
        VfsFile(name, "/src/$name", dir, 1L, 0L, "evil")

    private val badNames = listOf("../evil", "..", ".", "", "a/b", "ok\u0000x", "/abs", "..\u0000")

    @Test
    fun hostileSourceNamesNeverWriteAndMoveDoesNotDeleteSource() = runTest {
        val root = tmp.newFolder("dest")
        val outside = java.io.File(root.parentFile, "evil")
        val src = HostileSource()
        val engine = TransferEngine(src, LocalVfsProvider(ioDispatcher = StandardTestDispatcher(testScheduler)), ioDispatcher = StandardTestDispatcher(testScheduler))

        val result = engine.execute(
            TransferRequest("j", TransferOperation.MOVE, badNames.map { vf(it) }, root.absolutePath, "local")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }

        assertEquals(0, result.filesTransferred)
        assertEquals(badNames.size, result.errors.size)
        assertEquals("tak ada penulisan di folder tujuan", 0, root.list()!!.size)
        assertFalse("tidak keluar dari folder tujuan", outside.exists())
        assertTrue("MOVE tidak menghapus sumber", src.deleted.isEmpty())
    }

    @Test
    fun controlCharNamesAreSkippedForAnyProviderWhileLegalNamesTransfer() = runTest {
        val root = tmp.newFolder("dest3")
        val ctl = listOf("a\r\nDELE x", "a\nb", "a\rb", "tab\tname", "c1\u0085x", "del\u007Fx", "esc\u001bx")
        val legal = listOf("sp ace.txt", "uni\u00e9\u4e2d.txt", "emoji\uD83D\uDE00.txt", "a..b", "[x]*?", "back\\slash")
        val src = HostileSource()
        val engine = TransferEngine(src, LocalVfsProvider(ioDispatcher = StandardTestDispatcher(testScheduler)), ioDispatcher = StandardTestDispatcher(testScheduler))

        val result = engine.execute(
            TransferRequest("j", TransferOperation.MOVE, (ctl + legal).map { vf(it) }, root.absolutePath, "local")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }

        assertEquals(ctl.size, result.errors.size)
        assertEquals("tidak dihitung ganda sebagai gagal DAN dilewati", 0, result.filesSkipped)
        assertTrue("galat tak memuat CR/LF mentah", result.errors.none { it.contains('\r') || it.contains('\n') })
        assertEquals(legal.size, result.filesTransferred)
        assertEquals("sumber nama hostile tak dihapus", legal.size, src.deleted.size)
        assertTrue(src.deleted.none { p -> ctl.any { p.endsWith(it) } })
    }

    @Test
    fun hostileChildInsideDirectoryIsSkippedButSafeSiblingsTransfer() = runTest {
        val root = tmp.newFolder("dest2")
        val src = HostileSource(
            mapOf("/src/d" to listOf(vf("../../pwn"), vf("good.txt")))
        )
        val engine = TransferEngine(src, LocalVfsProvider(ioDispatcher = StandardTestDispatcher(testScheduler)), ioDispatcher = StandardTestDispatcher(testScheduler))

        val result = engine.execute(
            TransferRequest("j", TransferOperation.COPY, listOf(vf("d", dir = true)), root.absolutePath, "local")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }

        assertEquals(1, result.filesTransferred)
        assertEquals(1, result.errors.size)
        assertTrue(java.io.File(root, "d/good.txt").exists())
        assertFalse(java.io.File(root.parentFile, "pwn").exists())
        assertFalse(java.io.File(root, "pwn").exists())
    }

    @Test
    fun entryNamesRules() {
        for (n in badNames) assertFalse("'$n'", EntryNames.isSafeComponent(n))
        for (n in listOf("a b", "..a", "a..", "ok.txt", "\\back", "[x]*?")) assertTrue(n, EntryNames.isSafeComponent(n))
        assertFalse(EntryNames.isSafeListedName("a\nb"))
        assertFalse(EntryNames.isSafeListedName("a\u0085b"))
        assertFalse(EntryNames.isSafeListedName("a\u007Fb"))
        assertTrue(EntryNames.isSafeListedName("‮bidi"))
    }

    @Test
    fun localProviderRejectsTraversalOnWritePaths() = runTest {
        val dir = tmp.newFolder("lp")
        val p = LocalVfsProvider(ioDispatcher = StandardTestDispatcher(testScheduler))
        val evil = "${dir.absolutePath}/../escaped"

        assertTrue(p.createDirectory(evil).isFailure)
        assertFalse(java.io.File(dir.parentFile, "escaped").exists())
        val f = java.io.File(dir, "a.txt").apply { writeText("1") }
        assertTrue(p.rename(f.absolutePath, evil).isFailure)
        assertTrue(f.exists())
        var threw = false
        try { p.openOutputStream(evil, true) } catch (_: java.io.IOException) { threw = true }
        assertTrue(threw)
        assertFalse(java.io.File(dir.parentFile, "escaped").exists())
    }
}
