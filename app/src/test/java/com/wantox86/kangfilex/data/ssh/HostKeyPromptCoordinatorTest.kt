package com.wantox86.kangfilex.data.ssh

import com.wantox86.kangfilex.domain.vfs.HostKeyDecision
import com.wantox86.kangfilex.domain.vfs.HostKeyPrompt
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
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
        val c = HostKeyPromptCoordinator()
        c.setUiAttached(true)
        val first = async { c.confirm(prompt) }
        val second = async { c.confirm(prompt.copy(host = "other")) }
        advanceUntilIdle()

        c.setUiAttached(false)
        c.resolve(c.pending.value!!.id, HostKeyDecision.REJECT)
        advanceUntilIdle()

        assertEquals(HostKeyDecision.REJECT, first.await())
        assertEquals(HostKeyDecision.UNAVAILABLE, second.await())
    }
}
