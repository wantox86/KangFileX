package com.wantox86.kangfilex.data.smb

import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.RecursionDepthExceededException
import com.wantox86.kangfilex.domain.vfs.RecursionLimits
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * M1/m1/m3: hapus SMB tidak boleh menelusuri junction/symlink (pada server Windows smbj mengikuti reparse point
 * tanpa FILE_OPEN_REPARSE_POINT, sehingga yang terhapus adalah ISI TARGET). Server palsu mensimulasikan itu:
 * `delete(non-rekursif)` pada entri link ikut menghapus target (perilaku berbahaya yang harus dihindari).
 */
class SmbDeleteSymlinkTest {

    /** Filesystem in-memory: path -> node. Link menyimpan target; operasi primitif `delete` MENGIKUTI link. */
    private class FakeFs : SmbShareSession {
        class Node(val dir: Boolean, val target: String? = null, var data: Int = 0, val silent: Boolean = false)

        val nodes = linkedMapOf<String, Node>("" to Node(true))
        val log = mutableListOf<String>()
        val ids = HashMap<String, Long>()
        override val isConnected = true

        fun dir(p: String) { nodes[p] = Node(true) }
        fun file(p: String) { nodes[p] = Node(false, data = 1) }
        fun linkDir(p: String, target: String) { nodes[p] = Node(true, target) }
        /** Meniru Samba: alias folder yang listing-nya TIDAK menandai symlink (stat mengikuti link). */
        fun silentAlias(p: String, target: String) { nodes[p] = Node(true, target, silent = true) }
        fun linkFile(p: String, target: String) { nodes[p] = Node(false, target) }

        override fun list(path: String): List<SmbEntry> {
            log += "list $path"
            // Listing folder link = isi target (server menyelesaikan link).
            val real = nodes[path]?.target ?: path
            if (nodes[real]?.dir != true) throw FileNotFoundException(path)
            val prefix = if (real.isEmpty()) "" else "$real/"
            return nodes.entries.filter { it.key.isNotEmpty() && it.key.startsWith(prefix) && !it.key.removePrefix(prefix).contains('/') }
                .map { (k, n) -> SmbEntry(k.removePrefix(prefix), n.dir, 0L, 0L, isSymlink = n.target != null && !n.silent, fileId = ids[k] ?: 0L) }
        }

        override fun delete(path: String, recursive: Boolean) {
            log += "delete $path"
            val n = nodes[path] ?: throw FileNotFoundException(path)
            // Primitif mengikuti reparse point: yang dihapus target-nya (data di dalamnya ikut hilang).
            val victim = n.target ?: path
            val prefix = "$victim/"
            if (n.dir && n.target != null) nodes.keys.filter { it.startsWith(prefix) }.forEach { nodes.remove(it) }
            nodes.remove(victim)
            nodes.remove(path)
        }

        override fun deleteFile(path: String) { log += "deleteFile $path"; delete(path, recursive = false) }
        override fun deleteDir(path: String) { log += "deleteDir $path"; delete(path, recursive = false) }

        override fun deleteLink(path: String) {
            log += "deleteLink $path"
            val n = nodes[path] ?: throw FileNotFoundException(path)
            require(n.target != null && !n.dir) { "deleteLink hanya untuk link file" }
            nodes.remove(path)
        }

        override fun openRead(path: String): InputStream = throw UnsupportedOperationException()
        override fun openWrite(path: String, overwrite: Boolean): OutputStream = throw UnsupportedOperationException()
        override fun mkdir(path: String) { nodes[path] = Node(true) }
        override fun rename(oldPath: String, newPath: String) = throw UnsupportedOperationException()
        override fun exists(path: String) = path in nodes
        override fun isDirectory(path: String) = nodes[path]?.dir == true
        override fun close() = Unit
    }

    private fun TestScope.provider(fs: FakeFs): SmbVfsProvider {
        val config = ServerConfig(
            id = "smb1", label = "NAS", protocol = ProtocolType.SMB, host = "10.0.0.1", port = 445,
            rootPath = "/", username = "u", authType = AuthType.PASSWORD, shareName = "S"
        )
        return SmbVfsProvider(config, "pw", { _, _ -> fs }, StandardTestDispatcher(testScheduler))
    }

    @Test
    fun deletingSelectedJunctionFolderIsRefusedAndTargetContentsUntouched() = runTest {
        val fs = FakeFs().apply { dir("real"); file("real/a"); file("real/b"); linkDir("J", "real") }
        val r = provider(fs).delete("/J", recursive = true)
        val e = r.exceptionOrNull()
        assertTrue("harus galat jelas: $e", e is IOException && e.message!!.contains("symlink/junction"))
        assertTrue(fs.nodes.keys.containsAll(listOf("real", "real/a", "real/b", "J")))
        assertTrue("tak ada hapus sama sekali", fs.log.none { it.startsWith("delete") })
    }

    @Test
    fun deletingSelectedJunctionNonRecursiveIsAlsoRefused() = runTest {
        val fs = FakeFs().apply { dir("real"); file("real/a"); linkDir("J", "real") }
        assertTrue(provider(fs).delete("/J", recursive = false).isFailure)
        assertTrue(fs.nodes.containsKey("real/a"))
    }

    @Test
    fun deletingSelectedFileLinkRemovesOnlyTheLinkViaNoFollowDelete() = runTest {
        val fs = FakeFs().apply { file("t.txt"); linkFile("L", "t.txt") }
        assertTrue(provider(fs).delete("/L", recursive = false).isSuccess)
        assertFalse(fs.nodes.containsKey("L"))
        assertTrue("target file utuh", fs.nodes.containsKey("t.txt"))
        assertTrue(fs.log.contains("deleteLink L"))
    }

    @Test
    fun childJunctionIsDetectedBeforeAnythingIsDeleted() = runTest {
        val fs = FakeFs().apply {
            dir("d"); file("d/a"); dir("d/sub"); file("d/sub/b"); dir("outside"); file("outside/keep"); linkDir("d/sub/J", "outside")
        }
        val r = provider(fs).delete("/d", recursive = true)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("J"))
        // pre-scan: tidak ada state parsial
        assertTrue(fs.nodes.keys.containsAll(listOf("d/a", "d/sub/b", "d/sub/J", "outside/keep")))
        assertTrue(fs.log.none { it.startsWith("delete") })
    }

    @Test
    fun childFileLinkIsRemovedAsLinkWhileTargetSurvives() = runTest {
        val fs = FakeFs().apply { dir("d"); file("d/a"); file("other.txt"); linkFile("d/L", "other.txt") }
        assertTrue(provider(fs).delete("/d", recursive = true).isSuccess)
        assertFalse(fs.nodes.keys.any { it.startsWith("d") })
        assertTrue(fs.nodes.containsKey("other.txt"))
    }

    @Test
    fun sanityRegularRecursiveDeleteAndMissingEntry() = runTest {
        val fs = FakeFs().apply { dir("d"); file("d/a"); dir("d/s"); file("d/s/b") }
        assertTrue(provider(fs).delete("/d", recursive = true).isSuccess)
        assertEquals(setOf(""), fs.nodes.keys)
        assertTrue(provider(fs).delete("/nope", recursive = true).exceptionOrNull() is FileNotFoundException)
    }

    @Test
    fun tooDeepTreeFailsBeforeAnythingIsDeleted() = runTest {
        val fs = FakeFs()
        var path = ""
        repeat(RecursionLimits.MAX_DEPTH + 3) { i -> path = if (path.isEmpty()) "d" else "$path/d"; fs.dir(path); if (i == 0) fs.file("d/f") }
        val r = provider(fs).delete("/d", recursive = true)
        assertTrue(r.exceptionOrNull() is RecursionDepthExceededException)
        assertTrue("tak ada state parsial", fs.nodes.containsKey("d/f") && fs.log.none { it.startsWith("delete") })
    }

    @Test
    fun linkReparseTagsIncludeWslSymlink() {
        assertTrue(isLinkReparseTag(0xA000001DL))
    }

    @Test
    fun recursiveDeleteUsesDirectPrimitivesWithoutExistenceProbing() = runTest {
        val fs = FakeFs().apply { dir("d"); file("d/a"); dir("d/s"); file("d/s/b") }
        assertTrue(provider(fs).delete("/d", recursive = true).isSuccess)
        assertEquals(setOf(""), fs.nodes.keys)
        assertEquals(listOf("deleteFile d/a", "deleteFile d/s/b", "deleteDir d/s", "deleteDir d").sorted(),
            fs.log.filter { it.startsWith("deleteFile") || it.startsWith("deleteDir") }.sorted())
    }

    @Test
    fun sameFolderIdAppearingTwiceInTreeIsRefusedBeforeDeletingAnything() = runTest {
        // Samba-like: d/y adalah symlink ke d/x yang tampil sebagai folder biasa; FileId sama -> fail-safe
        val fs = FakeFs().apply {
            dir("d"); dir("d/x"); file("d/x/keep"); silentAlias("d/y", "d/x")
            ids["d"] = 1; ids["d/x"] = 5; ids["d/y"] = 5
        }
        val r = provider(fs).delete("/d", recursive = true)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("tampak sama"))
        assertTrue(fs.nodes.containsKey("d/x/keep"))
        assertTrue(fs.log.none { it.startsWith("delete") })
    }

    @Test
    fun distinctFolderIdsOrUnknownIdsDoNotBlockDelete() = runTest {
        val fs = FakeFs().apply {
            dir("d"); dir("d/x"); dir("d/y"); file("d/y/f")
            ids["d/x"] = 5; ids["d/y"] = 6
        }
        assertTrue(provider(fs).delete("/d", recursive = true).isSuccess)
        val fs0 = FakeFs().apply { dir("d"); dir("d/x"); dir("d/y") } // fileId 0 = tak diketahui
        assertTrue(provider(fs0).delete("/d", recursive = true).isSuccess)
    }

    @Test
    fun symlinkToSiblingFolderOutsideTreeIsDetectedViaParentListingFileIds() = runTest {
        // Samba-like: d/lnk -> ../outside tampil sebagai folder biasa dengan FileId target (folder saudara d)
        val fs = FakeFs().apply {
            dir("d"); file("d/a"); dir("outside"); file("outside/precious"); silentAlias("d/lnk", "outside")
            ids["d"] = 1; ids["outside"] = 7; ids["d/lnk"] = 7
        }
        val r = provider(fs).delete("/d", recursive = true)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("tampak sama"))
        assertTrue(fs.nodes.containsKey("outside/precious"))
        assertTrue(fs.log.none { it.startsWith("delete") })
    }

    // ---- Ronde 4 (MAJOR-1): root yang dipilih ITU SENDIRI alias folder saudara (Samba `L -> S`) ----

    @Test
    fun selectedRootThatIsSilentAliasOfSiblingFolderIsRefusedAndTargetUntouched() = runTest {
        val fs = FakeFs().apply {
            dir("p"); dir("p/S"); file("p/S/precious"); dir("p/S/sub"); file("p/S/sub/x"); silentAlias("p/L", "p/S")
            ids["p"] = 1; ids["p/S"] = 9; ids["p/L"] = 9
        }
        val r = provider(fs).delete("/p/L", recursive = true)
        val msg = r.exceptionOrNull()!!.message!!
        assertTrue(msg, msg.contains("saudara") && msg.contains("tidak ada yang dihapus"))
        assertTrue(fs.nodes.keys.containsAll(listOf("p/S/precious", "p/S/sub/x", "p/L")))
        assertTrue("tak ada hapus sama sekali: ${fs.log}", fs.log.none { it.startsWith("delete") })
    }

    @Test
    fun rootWithUniqueFileIdAmongSiblingsStillDeletes() = runTest {
        val fs = FakeFs().apply {
            dir("p"); dir("p/S"); file("p/S/keep"); dir("p/T"); file("p/T/f")
            ids["p"] = 1; ids["p/S"] = 9; ids["p/T"] = 10
        }
        assertTrue(provider(fs).delete("/p/T", recursive = true).isSuccess)
        assertFalse(fs.nodes.keys.any { it.startsWith("p/T") })
        assertTrue(fs.nodes.containsKey("p/S/keep"))
    }

    @Test
    fun fileIdZeroAndMinusOneAreTreatedAsUnknownNotAsIdentity() = runTest {
        // server tanpa inode unik: semua saudara ber-FileId -1 atau 0 -> bukan bukti alias, hapus tetap jalan
        for (unknown in listOf(0L, -1L)) {
            val fs = FakeFs().apply {
                dir("p"); dir("p/A"); file("p/A/f"); dir("p/B"); file("p/B/g"); dir("p/A/s1"); dir("p/A/s2")
                ids["p/A"] = unknown; ids["p/B"] = unknown; ids["p/A/s1"] = unknown; ids["p/A/s2"] = unknown
            }
            assertTrue("id=$unknown", provider(fs).delete("/p/A", recursive = true).isSuccess)
            assertTrue(fs.nodes.containsKey("p/B/g"))
        }
    }

    @Test
    fun aliasInsideTreeWithFileIdMinusOneIsNotFalselyFlagged() = runTest {
        val fs = FakeFs().apply {
            dir("d"); dir("d/x"); dir("d/y"); ids["d/x"] = -1L; ids["d/y"] = -1L
        }
        assertTrue(provider(fs).delete("/d", recursive = true).isSuccess)
    }

    @Test
    fun existsStrictThrowsOnNetworkErrorWhileExistsStaysFalse() = runTest {
        val fs = FakeFs().apply { dir("d") }
        val broken = object : SmbShareSession by fs {
            override fun exists(path: String): Boolean = throw IOException("jaringan putus")
        }
        val p = provider(fs).let {
            SmbVfsProvider(
                ServerConfig(
                    id = "smb2", label = "NAS", protocol = ProtocolType.SMB, host = "10.0.0.1", port = 445,
                    rootPath = "/", username = "u", authType = AuthType.PASSWORD, shareName = "S"
                ),
                "pw", { _, _ -> broken }, StandardTestDispatcher(testScheduler)
            )
        }
        assertFalse("exists lama: fail-open", p.exists("/d"))
        var thrown: Throwable? = null
        try { p.existsStrict("/d") } catch (e: IOException) { thrown = e }
        assertTrue("existsStrict harus melempar", thrown != null)
    }
}
