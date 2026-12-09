package com.wantox86.kangfilex.data.ssh

import com.jcraft.jsch.HostKeyRepository
import com.wantox86.kangfilex.domain.vfs.HostKeyConfirmer
import com.wantox86.kangfilex.domain.vfs.HostKeyDecision
import com.wantox86.kangfilex.domain.vfs.HostKeyPrompt
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class FakeKnownHostStore : KnownHostStore {
    val rows = CopyOnWriteArrayList<KnownHost>()
    var failFind = false
    private val flow = MutableStateFlow<List<KnownHost>>(emptyList())

    override fun findByHostPort(host: String, port: Int): List<KnownHost> {
        if (failFind) throw IllegalStateException("db down")
        return rows.filter { it.host == host && it.port == port }
    }

    override fun replaceAll(entry: KnownHost) {
        rows.removeAll { it.host == entry.host && it.port == entry.port }
        rows.add(entry)
        flow.value = rows.toList()
    }

    override fun remove(host: String, port: Int, keyType: String) {
        rows.removeAll { it.host == host && it.port == port && it.keyType == keyType }
        flow.value = rows.toList()
    }

    override fun observeAll(): Flow<List<KnownHost>> = flow
}

class RecordingConfirmer(private val decision: HostKeyDecision) : HostKeyConfirmer {
    val prompts = CopyOnWriteArrayList<HostKeyPrompt>()
    override suspend fun confirm(prompt: HostKeyPrompt): HostKeyDecision {
        prompts.add(prompt)
        return decision
    }
}

class TofuHostKeyRepositoryTest {

    private val host = "files.example.test"
    private val keyA = ed25519Blob(1)
    private val keyB = ed25519Blob(2)

    private fun repo(
        store: KnownHostStore,
        confirmer: HostKeyConfirmer,
        port: Int = 22,
        timeout: Long = 5_000L
    ) = TofuHostKeyRepository(host, port, store, confirmer, nowMillis = { 1234L }, promptTimeoutMillis = timeout)

    @Test
    fun newHostTrustedStoresFingerprintAndReturnsOk() {
        val store = FakeKnownHostStore()
        val confirmer = RecordingConfirmer(HostKeyDecision.TRUST)
        val r = repo(store, confirmer)

        assertEquals(HostKeyRepository.OK, r.check(host, keyA))

        val p = confirmer.prompts.single()
        assertEquals(host, p.host)
        assertEquals(22, p.port)
        assertEquals("ssh-ed25519", p.keyType)
        assertEquals(HostKeyFingerprint.sha256(keyA), p.fingerprint)
        assertNull(p.previousFingerprint)
        val row = store.rows.single()
        assertEquals(HostKeyFingerprint.sha256(keyA), row.fingerprintSha256)
        assertEquals("ssh-ed25519", row.keyType)
        assertEquals(1234L, row.trustedAt)
        assertNull(r.failure)
    }

    @Test
    fun matchingKeyReturnsOkWithoutPrompt() {
        val store = FakeKnownHostStore()
        store.replaceAll(KnownHost(host, 22, "ssh-ed25519", HostKeyFingerprint.sha256(keyA), 1L))
        val confirmer = RecordingConfirmer(HostKeyDecision.REJECT)

        assertEquals(HostKeyRepository.OK, repo(store, confirmer).check(host, keyA))
        assertTrue(confirmer.prompts.isEmpty())
    }

    @Test
    fun newHostRejectedIsNotOkAndNothingStored() {
        val store = FakeKnownHostStore()
        val r = repo(store, RecordingConfirmer(HostKeyDecision.REJECT))

        assertNotEquals(HostKeyRepository.OK, r.check(host, keyA))
        assertEquals(HostKeyFailure.REJECTED_NEW, r.failure)
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun uiUnavailableFailsClosedAndNothingStored() {
        val store = FakeKnownHostStore()
        val r = repo(store, RecordingConfirmer(HostKeyDecision.UNAVAILABLE))

        assertNotEquals(HostKeyRepository.OK, r.check(host, keyA))
        assertEquals(HostKeyFailure.UNVERIFIED, r.failure)
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun changedKeyShowsOldAndNewAndRejectKeepsOldKey() {
        val store = FakeKnownHostStore()
        val oldFp = HostKeyFingerprint.sha256(keyA)
        store.replaceAll(KnownHost(host, 22, "ssh-ed25519", oldFp, 1L))
        val confirmer = RecordingConfirmer(HostKeyDecision.REJECT)
        val r = repo(store, confirmer)

        assertEquals(HostKeyRepository.CHANGED, r.check(host, keyB))

        val p = confirmer.prompts.single()
        assertTrue(p.isChanged)
        assertEquals(oldFp, p.previousFingerprint)
        assertEquals(HostKeyFingerprint.sha256(keyB), p.fingerprint)
        assertEquals(HostKeyFailure.REJECTED_CHANGED, r.failure)
        assertEquals(oldFp, store.rows.single().fingerprintSha256)
    }

    @Test
    fun changedKeyUiUnavailableIsNotOkAndKeepsOldKey() {
        val store = FakeKnownHostStore()
        val oldFp = HostKeyFingerprint.sha256(keyA)
        store.replaceAll(KnownHost(host, 22, "ssh-ed25519", oldFp, 1L))
        val r = repo(store, RecordingConfirmer(HostKeyDecision.UNAVAILABLE))

        assertNotEquals(HostKeyRepository.OK, r.check(host, keyB))
        assertEquals(oldFp, store.rows.single().fingerprintSha256)
    }

    @Test
    fun changedKeyExplicitReplaceStoresNewKeyAndDropsOld() {
        val store = FakeKnownHostStore()
        store.replaceAll(KnownHost(host, 22, "ssh-ed25519", HostKeyFingerprint.sha256(keyA), 1L))
        val r = repo(store, RecordingConfirmer(HostKeyDecision.TRUST))

        assertEquals(HostKeyRepository.OK, r.check(host, keyB))

        val row = store.rows.single()
        assertEquals(HostKeyFingerprint.sha256(keyB), row.fingerprintSha256)
    }

    @Test
    fun differentKeyTypeForKnownHostIsTreatedAsChanged() {
        val store = FakeKnownHostStore()
        store.replaceAll(KnownHost(host, 22, "ssh-ed25519", HostKeyFingerprint.sha256(keyA), 1L))
        val confirmer = RecordingConfirmer(HostKeyDecision.REJECT)

        assertNotEquals(HostKeyRepository.OK, repo(store, confirmer).check(host, rsaBlob(2048)))

        val p = confirmer.prompts.single()
        assertTrue("host dikenal dengan tipe lain harus berperingatan keras", p.isChanged)
        assertEquals("ssh-ed25519", p.previousKeyType)
    }

    @Test
    fun trustIsScopedPerPort() {
        val store = FakeKnownHostStore()
        store.replaceAll(KnownHost(host, 22, "ssh-ed25519", HostKeyFingerprint.sha256(keyA), 1L))
        val confirmer = RecordingConfirmer(HostKeyDecision.REJECT)

        assertNotEquals(HostKeyRepository.OK, repo(store, confirmer, port = 2222).check(host, keyA))

        assertEquals(1, confirmer.prompts.size)
        assertFalse(confirmer.prompts.single().isChanged)
    }

    @Test
    fun hostMatchingIsCaseInsensitive() {
        val store = FakeKnownHostStore()
        store.replaceAll(KnownHost(host, 22, "ssh-ed25519", HostKeyFingerprint.sha256(keyA), 1L))
        val r = TofuHostKeyRepository(
            "FILES.Example.TEST", 22, store, RecordingConfirmer(HostKeyDecision.REJECT)
        )
        assertEquals(HostKeyRepository.OK, r.check("x", keyA))
    }

    @Test
    fun weakOrUnknownKeyTypesAreRejectedWithoutPrompt() {
        val store = FakeKnownHostStore()
        val confirmer = RecordingConfirmer(HostKeyDecision.TRUST)
        val r = repo(store, confirmer)

        val dsa = blobOf("ssh-dss", byteArrayOf(1), byteArrayOf(2), byteArrayOf(3), byteArrayOf(4))
        assertNotEquals(HostKeyRepository.OK, r.check(host, dsa))
        assertEquals(HostKeyFailure.WEAK_KEY, r.failure)
        assertNotEquals(HostKeyRepository.OK, r.check(host, rsaBlob(1024)))
        assertEquals(HostKeyFailure.WEAK_KEY, r.failure)
        assertNotEquals(HostKeyRepository.OK, r.check(host, ByteArray(0)))
        assertNotEquals(HostKeyRepository.OK, r.check(host, null))
        assertNotEquals(HostKeyRepository.OK, r.check(host, byteArrayOf(9, 9, 9)))
        assertTrue(confirmer.prompts.isEmpty())
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun rsa2048IsAcceptableViaTofu() {
        val store = FakeKnownHostStore()
        assertEquals(
            HostKeyRepository.OK,
            repo(store, RecordingConfirmer(HostKeyDecision.TRUST)).check(host, rsaBlob(2048))
        )
        assertEquals("ssh-rsa", store.rows.single().keyType)
    }

    @Test
    fun confirmerExceptionFailsClosed() {
        val store = FakeKnownHostStore()
        val boom = HostKeyConfirmer { throw IllegalStateException("ui crashed") }
        val r = repo(store, boom)

        assertNotEquals(HostKeyRepository.OK, r.check(host, keyA))
        assertTrue(store.rows.isEmpty())
        assertEquals(HostKeyFailure.UNVERIFIED, r.failure)
    }

    @Test
    fun confirmerThatNeverAnswersTimesOutAndFailsClosed() {
        val store = FakeKnownHostStore()
        val hang = HostKeyConfirmer { awaitCancellation() }
        val r = repo(store, hang, timeout = 100L)

        assertNotEquals(HostKeyRepository.OK, r.check(host, keyA))
        assertTrue(store.rows.isEmpty())
        assertEquals(HostKeyFailure.UNVERIFIED, r.failure)
    }

    @Test
    fun storeFailureFailsClosed() {
        val store = FakeKnownHostStore().apply { failFind = true }
        val confirmer = RecordingConfirmer(HostKeyDecision.TRUST)

        assertNotEquals(HostKeyRepository.OK, repo(store, confirmer).check(host, keyA))
        assertTrue(confirmer.prompts.isEmpty())
    }

    @Test
    fun jschCannotAddOrRemoveKeysBehindOurBack() {
        val store = FakeKnownHostStore()
        store.replaceAll(KnownHost(host, 22, "ssh-ed25519", HostKeyFingerprint.sha256(keyA), 1L))
        val r = repo(store, RecordingConfirmer(HostKeyDecision.REJECT))

        r.add(null, null)
        r.remove(host, "ssh-ed25519")
        r.remove(host, "ssh-ed25519", keyA)

        assertEquals(1, store.rows.size)
        assertEquals(0, r.getHostKey().size)
    }

    @Test
    fun trustedKeyTypesListedForNegotiationPreference() {
        val store = FakeKnownHostStore()
        store.replaceAll(KnownHost(host, 22, "ecdsa-sha2-nistp256", "SHA256:x", 1L))
        assertEquals(listOf("ecdsa-sha2-nistp256"), repo(store, RecordingConfirmer(HostKeyDecision.REJECT)).trustedKeyTypes())
    }

    @Test
    fun promptTimeoutStaysBelowOpenSshLoginGraceTimeAndTestConnectionBudget() {
        assertTrue(TofuHostKeyRepository.PROMPT_TIMEOUT_MILLIS <= 90_000L)
        assertTrue(TofuHostKeyRepository.PROMPT_TIMEOUT_MILLIS < 120_000L)
    }

    @Test
    fun trustedByUserFlagOnlySetAfterExplicitTrust() {
        val trusted = repo(FakeKnownHostStore(), RecordingConfirmer(HostKeyDecision.TRUST))
        assertFalse(trusted.trustedByUser)
        trusted.check(host, keyA)
        assertTrue(trusted.trustedByUser)

        val rejected = repo(FakeKnownHostStore(), RecordingConfirmer(HostKeyDecision.REJECT))
        rejected.check(host, keyA)
        assertFalse(rejected.trustedByUser)
    }

    @Test
    fun uiDetachWhileWaitingOnCoordinatorFailsClosedQuicklyWithoutTrust() {
        val store = FakeKnownHostStore()
        val coordinator = HostKeyPromptCoordinator(detachGraceMs = 0).apply { setUiAttached(true) }
        val r = repo(store, coordinator, timeout = 60_000L)
        val result = java.util.concurrent.atomic.AtomicInteger(-1)
        val t = Thread { result.set(r.check(host, keyA)) }
        t.start()
        val deadline = System.currentTimeMillis() + 5_000
        while (coordinator.pending.value == null && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertNotNull("prompt harus sempat muncul", coordinator.pending.value)

        coordinator.setUiAttached(false)
        t.join(5_000)

        assertFalse("worker tak boleh tertahan", t.isAlive)
        assertNotEquals(HostKeyRepository.OK, result.get())
        assertEquals(HostKeyFailure.UNVERIFIED, r.failure)
        assertTrue(store.rows.isEmpty())
        assertNull(coordinator.pending.value)
    }

    @Test
    fun threadInterruptWhileWaitingFailsClosedQuickly() {
        val store = FakeKnownHostStore()
        val coordinator = HostKeyPromptCoordinator(detachGraceMs = 0).apply { setUiAttached(true) }
        val r = repo(store, coordinator, timeout = 60_000L)
        val result = java.util.concurrent.atomic.AtomicInteger(-1)
        val t = Thread { result.set(r.check(host, keyA)) }
        t.start()
        val deadline = System.currentTimeMillis() + 5_000
        while (coordinator.pending.value == null && System.currentTimeMillis() < deadline) Thread.sleep(10)

        t.interrupt()
        t.join(5_000)

        assertFalse(t.isAlive)
        assertNotEquals(HostKeyRepository.OK, result.get())
        assertTrue(store.rows.isEmpty())
    }
}
