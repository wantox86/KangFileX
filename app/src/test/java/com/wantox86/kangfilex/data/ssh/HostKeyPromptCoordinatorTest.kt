package com.wantox86.kangfilex.data.ssh

import com.wantox86.kangfilex.domain.vfs.HostKeyDecision
import com.wantox86.kangfilex.domain.vfs.HostKeyPrompt
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HostKeyPromptCoordinatorTest {

    private val prompt = HostKeyPrompt("h", 22, "ssh-ed25519", "SHA256:abc")

    @Test
    fun withoutUiRequestIsUnavailableAndNothingPending() = runTest {
        val c = HostKeyPromptCoordinator()

        assertEquals(HostKeyDecision.UNAVAILABLE, c.confirm(prompt))
        assertNull(c.pending.value)
    }

    @Test
    fun withUiPromptIsPublishedAndResolvedByUser() = runTest {
        val c = HostKeyPromptCoordinator()
        c.setUiAttached(true)

        val result = async { c.confirm(prompt) }
        advanceUntilIdle()
        val pending = c.pending.value
        assertNotNull(pending)
        assertEquals(prompt, pending!!.prompt)

        c.resolve(pending.id, HostKeyDecision.TRUST)
        assertEquals(HostKeyDecision.TRUST, result.await())
        assertNull(c.pending.value)
    }

    @Test
    fun staleOrWrongIdIsIgnored() = runTest {
        val c = HostKeyPromptCoordinator()
        c.setUiAttached(true)
        val result = async { c.confirm(prompt) }
        advanceUntilIdle()
        val id = c.pending.value!!.id

        c.resolve(id + 100, HostKeyDecision.TRUST)
        advanceUntilIdle()
        assertNotNull("jawaban id salah tidak boleh menyelesaikan prompt", c.pending.value)

        c.resolve(id, HostKeyDecision.REJECT)
        assertEquals(HostKeyDecision.REJECT, result.await())
    }

    @Test
    fun cancellationRemovesPromptAndNeverTrusts() = runTest {
        val c = HostKeyPromptCoordinator()
        c.setUiAttached(true)
        val result = async { c.confirm(prompt) }
        advanceUntilIdle()
        assertNotNull(c.pending.value)

        result.cancel()
        advanceUntilIdle()

        assertNull(c.pending.value)
    }

    @Test
    fun promptsAreAnsweredOneAtATime() = runTest {
        val c = HostKeyPromptCoordinator()
        c.setUiAttached(true)
        val first = async { c.confirm(prompt) }
        val second = async { c.confirm(prompt.copy(host = "other")) }
        advanceUntilIdle()
        assertEquals("h", c.pending.value!!.prompt.host)

        c.resolve(c.pending.value!!.id, HostKeyDecision.TRUST)
        advanceUntilIdle()
        assertEquals(HostKeyDecision.TRUST, first.await())
        assertEquals("other", c.pending.value!!.prompt.host)

        c.resolve(c.pending.value!!.id, HostKeyDecision.REJECT)
        assertEquals(HostKeyDecision.REJECT, second.await())
    }

    @Test
    fun uiDetachedAfterQueuedRequestFailsClosed() = runTest {
        val c = HostKeyPromptCoordinator(detachGraceMs = 0)
        c.setUiAttached(true)
        val first = async { c.confirm(prompt) }
        val second = async { c.confirm(prompt.copy(host = "other")) }
        advanceUntilIdle()

        c.setUiAttached(false)
        advanceUntilIdle()

        assertEquals("prompt aktif dibatalkan saat UI lepas", HostKeyDecision.UNAVAILABLE, first.await())
        assertEquals(HostKeyDecision.UNAVAILABLE, second.await())
        assertNull(c.pending.value)
    }

    @Test
    fun uiDetachWhilePromptWaitingRejectsImmediatelyAndIgnoresLateAnswer() = runTest {
        val c = HostKeyPromptCoordinator(detachGraceMs = 0)
        c.setUiAttached(true)
        val result = async { c.confirm(prompt) }
        advanceUntilIdle()
        val id = c.pending.value!!.id

        c.setUiAttached(false)
        advanceUntilIdle()

        assertEquals(HostKeyDecision.UNAVAILABLE, result.await())
        assertNull(c.pending.value)
        c.resolve(id, HostKeyDecision.TRUST) // jawaban basi tak boleh berpengaruh
        assertEquals(HostKeyDecision.UNAVAILABLE, c.confirm(prompt))
    }

    @Test
    fun reattachAfterDetachAsksAgain() = runTest {
        val c = HostKeyPromptCoordinator()
        c.setUiAttached(true); c.setUiAttached(false); c.setUiAttached(true)
        val result = async { c.confirm(prompt) }
        advanceUntilIdle()
        assertNotNull(c.pending.value)
        c.resolve(c.pending.value!!.id, HostKeyDecision.TRUST)
        assertEquals(HostKeyDecision.TRUST, result.await())
    }

    @Test
    fun briefDetachThenReattachKeepsPromptWaitingAndAnswerable() = runTest {
        val c = HostKeyPromptCoordinator(detachGraceMs = 800, scope = backgroundScope)
        c.setUiAttached(true)
        val result = async { c.confirm(prompt) }
        advanceUntilIdle()
        val before = c.pending.value!!

        c.setUiAttached(false) // rotasi: activity lama berhenti
        advanceTimeBy(300)
        c.setUiAttached(true) // activity baru tampil
        advanceTimeBy(5_000) // lewat masa tenggang: detach lama tak boleh berlaku
        assertEquals("prompt sama masih menunggu", before, c.pending.value)
        assertEquals(false, result.isCompleted)

        c.resolve(before.id, HostKeyDecision.TRUST)
        assertEquals(HostKeyDecision.TRUST, result.await())
    }

    @Test
    fun detachBeyondGraceFailsClosedAndLateAnswerIgnored() = runTest {
        val c = HostKeyPromptCoordinator(detachGraceMs = 800, scope = backgroundScope)
        c.setUiAttached(true)
        val result = async { c.confirm(prompt) }
        advanceUntilIdle()
        val id = c.pending.value!!.id

        c.setUiAttached(false)
        advanceTimeBy(799)
        assertEquals("masih dalam masa tenggang", false, result.isCompleted)
        advanceTimeBy(2)
        advanceUntilIdle()

        assertEquals(HostKeyDecision.UNAVAILABLE, result.await())
        assertNull(c.pending.value)
        c.resolve(id, HostKeyDecision.TRUST)
        assertEquals(HostKeyDecision.UNAVAILABLE, c.confirm(prompt))
    }

    @Test
    fun repeatedDetachDoesNotExtendGraceAndReattachLaterDoesNotResurrect() = runTest {
        val c = HostKeyPromptCoordinator(detachGraceMs = 800, scope = backgroundScope)
        c.setUiAttached(true)
        val result = async { c.confirm(prompt) }
        advanceUntilIdle()

        c.setUiAttached(false)
        advanceTimeBy(500)
        c.setUiAttached(false) // panggilan false berulang tak boleh memperpanjang tenggang
        advanceTimeBy(400)
        advanceUntilIdle()
        assertEquals(HostKeyDecision.UNAVAILABLE, result.await())

        c.setUiAttached(true) // attach setelahnya hanya untuk permintaan BARU
        val again = async { c.confirm(prompt) }
        advanceUntilIdle()
        assertNotNull(c.pending.value)
        c.resolve(c.pending.value!!.id, HostKeyDecision.REJECT)
        assertEquals(HostKeyDecision.REJECT, again.await())
    }

    @Test
    fun slowActivityRecreateKeepsPromptWaiting() = runTest {
        val c = HostKeyPromptCoordinator(scope = backgroundScope)
        c.setUiAttached(true)
        val result = async { c.confirm(prompt) }
        advanceUntilIdle()
        val before = c.pending.value!!

        c.setUiAttached(false, recreating = true) // ON_STOP karena rotasi
        c.setUiAttached(false, recreating = true) // onDispose
        advanceTimeBy(2_800) // relaunch terlama yang terukur
        c.setUiAttached(false) // komposisi activity baru sebelum STARTED: tidak memendekkan tenggang
        advanceTimeBy(1_000)
        c.setUiAttached(true)
        advanceTimeBy(60_000)

        assertEquals(before, c.pending.value)
        assertEquals(false, result.isCompleted)
        c.resolve(before.id, HostKeyDecision.TRUST)
        assertEquals(HostKeyDecision.TRUST, result.await())
    }

    @Test
    fun recreateThatNeverReattachesFailsClosed() = runTest {
        val c = HostKeyPromptCoordinator(scope = backgroundScope)
        c.setUiAttached(true)
        val result = async { c.confirm(prompt) }
        advanceUntilIdle()
        val id = c.pending.value!!.id

        c.setUiAttached(false, recreating = true)
        advanceTimeBy(HostKeyPromptCoordinator.RECREATE_GRACE_MS + 1)
        advanceUntilIdle()

        assertEquals(HostKeyDecision.UNAVAILABLE, result.await())
        assertNull(c.pending.value)
        c.resolve(id, HostKeyDecision.TRUST)
        assertEquals(HostKeyDecision.UNAVAILABLE, c.confirm(prompt))
    }

    @Test
    fun goingToBackgroundStillUsesShortGrace() = runTest {
        val c = HostKeyPromptCoordinator(scope = backgroundScope)
        c.setUiAttached(true)
        val result = async { c.confirm(prompt) }
        advanceUntilIdle()

        c.setUiAttached(false)
        advanceTimeBy(HostKeyPromptCoordinator.DETACH_GRACE_MS + 1)
        advanceUntilIdle()

        assertEquals(HostKeyDecision.UNAVAILABLE, result.await())
    }
}
