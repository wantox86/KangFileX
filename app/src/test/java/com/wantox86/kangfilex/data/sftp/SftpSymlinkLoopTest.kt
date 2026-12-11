package com.wantox86.kangfilex.data.sftp

import com.wantox86.kangfilex.domain.transfer.ConflictAction
import com.wantox86.kangfilex.domain.transfer.ConflictDecision
import com.wantox86.kangfilex.domain.transfer.TransferEngine
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferRequest
import com.wantox86.kangfilex.domain.vfs.RecursionDepthExceededException
import com.wantox86.kangfilex.domain.vfs.RecursionLimits
import com.wantox86.kangfilex.data.local.LocalVfsProvider
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SftpSymlinkLoopTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun TestScope.provider(c: FakeSftpConnector) =
        SftpVfsProvider(sftpConfig(), "pw", c, StandardTestDispatcher(testScheduler))

    @Test
    fun listFilesReportsSymlinkFlagFromServerEntries() = runTest {
        val c = FakeSftpConnector()
        c.fs.dir("/t"); c.fs.file("/t/a"); c.fs.link("/t/up", toDir = true); c.fs.link("/t/dangling", toDir = false)
        val byName = provider(c).listFiles("/t").getOrThrow().associateBy { it.name }
        assertFalse(byName.getValue("a").isSymlink)
        assertTrue(byName.getValue("up").isSymlink)
        assertTrue(byName.getValue("dangling").isSymlink)
    }

    @Test
    fun copyDownFromSftpSkipsSymlinkLoopsAndNeverListsThem() = runTest {
        val c = FakeSftpConnector()
        c.fs.dir("/t"); c.fs.file("/t/a.txt", "A"); c.fs.dir("/t/sub"); c.fs.file("/t/sub/b.txt", "B")
        c.fs.link("/t/up", toDir = true); c.fs.link("/t/sub/self", toDir = true); c.fs.link("/t/lf", toDir = false)
        val sftp = provider(c)
        val dst = tmp.newFolder("dst")
        val engine = TransferEngine(
            sftp, LocalVfsProvider(ioDispatcher = StandardTestDispatcher(testScheduler)),
            ioDispatcher = StandardTestDispatcher(testScheduler)
        )

        val src = sftp.listFiles("/").getOrThrow().first { it.name == "t" }
        val r = engine.execute(
            TransferRequest("j", TransferOperation.COPY, listOf(src), dst.absolutePath, "local")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }

        assertEquals(2, r.filesTransferred)
        assertEquals(3, r.symlinksSkipped)
        assertTrue(r.errors.isEmpty())
        assertFalse(c.fs.ops.any { it == "list /t/up" || it == "list /t/sub/self" })
    }

    @Test
    fun moveFromSftpKeepsSymlinksOnServerAndDoesNotDeleteFolder() = runTest {
        val c = FakeSftpConnector()
        c.fs.dir("/t"); c.fs.file("/t/a.txt", "A"); c.fs.link("/t/up", toDir = true)
        val sftp = provider(c)
        val dst = tmp.newFolder("dst2")
        java.io.File(dst, "t").mkdirs() // paksa merge (bukan rename)
        val engine = TransferEngine(
            sftp, LocalVfsProvider(ioDispatcher = StandardTestDispatcher(testScheduler)),
            ioDispatcher = StandardTestDispatcher(testScheduler)
        )
        val src = sftp.listFiles("/").getOrThrow().first { it.name == "t" }
        val r = engine.execute(
            TransferRequest("j", TransferOperation.MOVE, listOf(src), dst.absolutePath, "local")
        ) { ConflictDecision(ConflictAction.OVERWRITE) }

        assertEquals(1, r.filesTransferred)
        assertEquals(1, r.symlinksSkipped)
        assertTrue(c.fs.nodes.containsKey("/t/up"))
        assertTrue(c.fs.nodes.containsKey("/t"))
        assertFalse(c.fs.nodes.containsKey("/t/a.txt"))
    }

    @Test
    fun recursiveDeleteHasDepthGuard() = runTest {
        val c = FakeSftpConnector()
        var path = ""
        repeat(RecursionLimits.MAX_DEPTH + 5) { path += "/d"; c.fs.dir(path) }
        val r = provider(c).delete("/d", recursive = true)
        assertTrue(r.exceptionOrNull() is RecursionDepthExceededException)
        assertTrue(c.fs.nodes.containsKey("/d"))
        // pre-check kedalaman: tidak ada rm/rmdir sama sekali (bukan state parsial)
        assertTrue(c.fs.ops.none { it.startsWith("rm ") || it.startsWith("rmdir ") })
    }
}
