package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream

/**
 * F1/F3: server yang menyelesaikan symlink di sisi server tanpa memberi tahu klien (Samba lewat SMB, FTP dengan
 * symlink dibuang parser). Provider palsu ini meniru Samba: listing memakai stat() (alias `L` tampil sebagai folder
 * biasa tanpa penanda symlink), `canonicalPathOrNull` = null, rename ke dalam diri ditolak server, dan menulis ke
 * `L/x` sebenarnya menulis ke `S/x`.
 */
class TransferEngineServerSideSymlinkTest {

    /** node: path nyata -> isi (null = folder). [aliases]: prefix alias -> prefix nyata. */
    private class SambaLikeProvider(val aliases: Map<String, String>) : VfsProvider {
        override val providerId = "samba"
        val nodes = linkedMapOf<String, ByteArray?>("/" to null)

        fun dir(p: String) { nodes[p] = null }
        fun file(p: String, text: String) { nodes[p] = text.toByteArray() }

        private fun real(path: String): String {
            val n = path.trimEnd('/').ifEmpty { "/" }
            for ((a, r) in aliases) {
                if (n == a) return r
                if (n.startsWith("$a/")) return r + n.removePrefix(a)
            }
            return n
        }

        private fun vf(path: String, isDir: Boolean, size: Long) =
            VfsFile(path.substringAfterLast('/'), path, isDir, size, 0L, providerId)

        override suspend fun connect() = Result.success(Unit)
        override suspend fun disconnect() = Unit
        override suspend fun isConnected() = true
        override suspend fun listFiles(path: String): Result<List<VfsFile>> {
            val r = real(path)
            if (r != "/" && !nodes.containsKey(r)) return Result.failure(FileNotFoundException(path))
            val prefix = if (r == "/") "/" else "$r/"
            val shown = if (path == "/") "" else path.trimEnd('/')
            val real = nodes.entries
                .filter { it.key != "/" && it.key.startsWith(prefix) && !it.key.removePrefix(prefix).contains('/') }
                .map { (k, v) -> vf("$shown/${k.removePrefix(prefix)}", v == null, v?.size?.toLong() ?: 0L) }
            // alias muncul sebagai folder biasa (stat mengikuti link), tanpa isSymlink
            val aliasEntries = aliases.keys
                .filter { it.substringBeforeLast('/').ifEmpty { "/" } == (if (path == "/") "/" else path.trimEnd('/')) }
                .map { vf("$shown/${it.substringAfterLast('/')}", true, 0L) }
            return Result.success(real + aliasEntries)
        }
        override suspend fun openInputStream(path: String): InputStream =
            ByteArrayInputStream(nodes[real(path)] ?: throw FileNotFoundException(path))
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream {
            val r = real(path)
            return object : ByteArrayOutputStream() {
                override fun close() { super.close(); nodes[r] = toByteArray() }
            }
        }
        override suspend fun createDirectory(path: String): Result<Unit> {
            nodes[real(path)] = null; return Result.success(Unit)
        }
        override suspend fun delete(path: String, recursive: Boolean): Result<Unit> {
            val r = real(path)
            nodes.keys.filter { it == r || it.startsWith("$r/") }.forEach { nodes.remove(it) }
            return Result.success(Unit)
        }
        // server menolak rename folder ke dalam dirinya sendiri
        override suspend fun rename(oldPath: String, newPath: String): Result<Unit> {
            val o = real(oldPath)
            val n = real(newPath)
            if (n == o || n.startsWith("$o/")) return Result.failure(java.io.IOException("EINVAL"))
            val moving = nodes.keys.filter { it == o || it.startsWith("$o/") }
            moving.forEach { k -> nodes[n + k.removePrefix(o)] = nodes.remove(k) }
            return Result.success(Unit)
        }
        override suspend fun exists(path: String) = real(path).let { it == "/" || nodes.containsKey(it) }
        override suspend fun canonicalPathOrNull(path: String): String? = null
    }

    private fun TestScope.engine(p: VfsProvider) =
        TransferEngine(p, ioDispatcher = StandardTestDispatcher(testScheduler))

    private fun seed(aliases: Map<String, String>) = SambaLikeProvider(aliases).apply {
        dir("/S"); file("/S/a.txt", "AAA"); dir("/S/sub"); file("/S/sub/b.txt", "BBB")
        dir("/S/C"); file("/S/C/c.txt", "CCC")
        dir("/D")
    }

    private fun src(path: String) = VfsFile(path.substringAfterLast('/'), path, true, 0L, 0L, "samba")

    private fun contents(p: SambaLikeProvider) = p.nodes.filterValues { it != null }.values.map { String(it!!) }.sorted()

    @Test
    fun moveIntoServerSideAliasOfItselfKeepsSourceAndData() = runTest {
        val p = seed(mapOf("/L" to "/S"))
        val before = contents(p)

        val result = engine(p).execute(
            TransferRequest("j", TransferOperation.MOVE, listOf(src("/S")), "/L")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }

        assertTrue("sumber S harus dipertahankan", p.nodes.containsKey("/S"))
        assertTrue("harus ada galat/peringatan jelas: ${result.errors}", result.errors.any { it.contains("tidak dipindah") })
        assertEquals("tak ada data hilang", before, contents(p))
        assertEquals("tak ada yang disalin/dipindah sama sekali", 0, result.filesTransferred)
        assertEquals("a.txt tetap di tempat asal", "AAA", String(p.nodes["/S/a.txt"]!!))
        assertFalse("folder kosong S/S yang tadi dibuat dibuang lagi", p.nodes.containsKey("/S/S"))
    }

    @Test
    fun moveFolderIntoAliasOfItsOwnChildKeepsEveryData() = runTest {
        // F3: L -> /S/C ; pindahkan S ke L: salinan jatuh di /S/C/S (di dalam C dan di dalam S)
        val p = seed(mapOf("/L" to "/S/C"))
        val before = contents(p)

        val result = engine(p).execute(
            TransferRequest("j", TransferOperation.MOVE, listOf(src("/S")), "/L")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }

        assertTrue(p.nodes.containsKey("/S"))
        assertTrue("folder anak C juga dipertahankan", p.nodes.containsKey("/S/C"))
        assertTrue(result.errors.isNotEmpty())
        assertEquals(before, contents(p))
    }

    @Test
    fun legitimateMoveToOrdinaryDestinationStillDeletesSource() = runTest {
        val p = seed(mapOf("/L" to "/S"))

        val result = engine(p).execute(
            TransferRequest("j", TransferOperation.MOVE, listOf(src("/S")), "/D")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }

        // fast-path rename sukses (/S -> /D/S) atau copy+delete; keduanya harus mengosongkan sumber
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertFalse(p.nodes.containsKey("/S"))
        assertEquals("AAA", String(p.nodes["/D/S/a.txt"]!!))
        assertEquals("BBB", String(p.nodes["/D/S/sub/b.txt"]!!))
    }

    @Test
    fun legitimateCopyDeleteMoveWithoutRenameDeletesSourceAfterReverify() = runTest {
        // paksa jalur copy+delete: tujuan sudah punya folder S (merge) -> tak ada fast-path
        val p = seed(emptyMap()).apply { dir("/D/S") }

        val result = engine(p).execute(
            TransferRequest("j", TransferOperation.MOVE, listOf(src("/S")), "/D")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }

        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertFalse(p.nodes.containsKey("/S"))
        assertEquals("CCC", String(p.nodes["/D/S/C/c.txt"]!!))
    }

    @Test
    fun entryAddedByThirdPartyDuringTransferKeepsSource() = runTest {
        val p = seed(emptyMap()).apply { dir("/D/S") }
        var injected = false
        val wrapper = object : VfsProvider by p {
            override suspend fun openInputStream(path: String): InputStream {
                if (!injected) { injected = true; p.file("/S/new-from-other.txt", "NEW") }
                return p.openInputStream(path)
            }
        }

        val result = engine(wrapper).execute(
            TransferRequest("j", TransferOperation.MOVE, listOf(src("/S")), "/D")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }

        assertTrue(p.nodes.containsKey("/S/new-from-other.txt"))
        assertTrue(result.errors.any { it.contains("entri baru") })
    }

    @Test
    fun hiddenExistingDestinationComponentIsTreatedAsUnverifiedNotSafe() = runTest {
        // FTP: symlink dibuang dari listing tetapi exists() true -> destPathRisk harus menolak MOVE folder
        val p = seed(emptyMap())
        val hiding = object : VfsProvider by p {
            override suspend fun listFiles(path: String): Result<List<VfsFile>> =
                p.listFiles(path).map { l -> l.filter { it.name != "hidden" } }
            override suspend fun exists(path: String) = path == "/hidden" || p.exists(path)
            override suspend fun existsStrict(path: String) = path == "/hidden" || p.exists(path)
            override suspend fun canonicalPathOrNull(path: String): String? = null
        }
        try {
            engine(hiding).execute(
                TransferRequest("j", TransferOperation.MOVE, listOf(src("/S")), "/hidden/x")
            ) { ConflictDecision(ConflictAction.OVERWRITE) }
            org.junit.Assert.fail("harus ditolak")
        } catch (e: TransferException) {
            assertTrue(e.message!!, e.message!!.contains("tersembunyi"))
        }
        assertTrue(p.nodes.containsKey("/S"))
    }
}
