package com.wantox86.kangfilex.data.sftp

import com.wantox86.kangfilex.domain.transfer.ConflictAction
import com.wantox86.kangfilex.domain.transfer.ConflictDecision
import com.wantox86.kangfilex.domain.transfer.TransferEngine
import com.wantox86.kangfilex.domain.transfer.TransferException
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferRequest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** KF-34 MINOR-1: `existsStrict` SFTP fail-closed (galat != "tidak ada"); transfer sah ke tujuan baru tetap jalan. */
class SftpExistsStrictTest {

    private fun TestScope.provider(c: FakeSftpConnector) =
        SftpVfsProvider(sftpConfig(), "pw", c, StandardTestDispatcher(testScheduler))

    @Test
    fun missingIsFalsePresentIsTrue() = runTest {
        val c = FakeSftpConnector().apply { fs.dir("/d"); fs.file("/d/a.txt", "x") }
        val p = provider(c)
        p.connect()
        assertTrue(p.existsStrict("/d/a.txt"))
        assertFalse(p.existsStrict("/d/tidak-ada"))
        assertTrue(p.existsStrict("/"))
    }

    @Test
    fun ioErrorThrowsInsteadOfClaimingMissingWhileLenientExistsSwallows() = runTest {
        val c = FakeSftpConnector().apply { fs.dir("/d") }
        val p = provider(c)
        p.connect()
        val ch = c.sessions.single().channels.single()
        ch.failNextOpWith = IOException("izin ditolak")
        try {
            p.existsStrict("/d")
            fail("harus melempar")
        } catch (_: IOException) {
        }
        ch.failNextOpWith = IOException("izin ditolak")
        assertFalse("exists biasa fail-open (alasan engine pakai existsStrict)", p.exists("/d"))
    }

    @Test
    fun engineStopsFailClosedOnRootCheckErrorButLegitimateNewDestinationStillWorks() = runTest {
        val c = FakeSftpConnector().apply { fs.dir("/src"); fs.file("/src/f.txt", "DATA"); fs.dir("/old"); fs.file("/old/keep.txt", "KEEP") }
        val p = provider(c)
        p.connect()
        val d = StandardTestDispatcher(testScheduler)
        val src = p.listFiles("/src").getOrThrow().first { it.name == "f.txt" }
        // sah: tujuan baru
        val ok = TransferEngine(p, ioDispatcher = d).execute(TransferRequest("j", TransferOperation.COPY, listOf(src), "/baru")) {
            ConflictDecision(ConflictAction.OVERWRITE)
        }
        assertTrue(ok.errors.toString(), ok.errors.isEmpty())
        assertEquals("DATA", String(c.fs.nodes["/baru/f.txt"]!!.data))
        // galat cek akar: berhenti sebelum menulis, folder lama utuh
        c.sessions.forEach { se -> se.channels.forEach { it.failStatPaths.add("/old") } }
        try {
            TransferEngine(p, ioDispatcher = d).execute(TransferRequest("j", TransferOperation.COPY, listOf(src), "/old")) {
                ConflictDecision(ConflictAction.OVERWRITE)
            }
            fail("harus gagal fail-closed")
        } catch (e: TransferException) {
            assertTrue(e.message!!, e.message!!.contains("galat jaringan"))
        }
        assertEquals("KEEP", String(c.fs.nodes["/old/keep.txt"]!!.data))
        assertFalse(c.fs.nodes.containsKey("/old/f.txt"))
    }
}
