package com.wantox86.kangfilex.data.ssh

import com.wantox86.kangfilex.domain.vfs.HostKeyConfirmer
import com.wantox86.kangfilex.domain.vfs.HostKeyDecision
import com.wantox86.kangfilex.domain.vfs.HostKeyPrompt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/** Prompt host key yang sedang menunggu jawaban UI. [id] unik agar jawaban basi tidak salah sasaran. */
data class PendingHostKeyPrompt(val id: Long, val prompt: HostKeyPrompt)

/**
 * Jembatan konfirmasi TOFU antara lapisan koneksi (thread I/O) dan UI. Hidup selama proses (di `AppContainer`),
 * sehingga prompt yang sedang tampil selamat dari rotasi layar.
 *
 * FAIL-CLOSED: bila UI tidak terpasang ([setUiAttached] false) saat permintaan datang, permintaan langsung
 * dijawab [HostKeyDecision.UNAVAILABLE] tanpa pernah mempercayai apa pun. Prompt dijawab satu per satu.
 */
class HostKeyPromptCoordinator : HostKeyConfirmer {

    private val ids = AtomicLong(0)
    private val serial = Mutex()
    private val _pending = MutableStateFlow<PendingHostKeyPrompt?>(null)
    val pending: StateFlow<PendingHostKeyPrompt?> = _pending.asStateFlow()

    // Satu lock untuk (uiAttached, waiting) agar "UI lepas" dan "prompt didaftarkan" tak bisa saling menyalip.
    private val lock = Any()
    private var uiAttached = false
    private var waiting: Pair<Long, CompletableDeferred<HostKeyDecision>>? = null

    /**
     * UI memberi tahu apakah ia tampil (>= STARTED). Saat berubah menjadi false (app ke latar belakang/layar mati/
     * UI dilepas), prompt AKTIF langsung dijawab [HostKeyDecision.UNAVAILABLE] dan antrean menyusul (tiap permintaan
     * antre memeriksa ulang [uiAttached]) sehingga thread I/O yang menunggu tidak tertahan dan tidak ada trust.
     */
    fun setUiAttached(attached: Boolean) {
        synchronized(lock) {
            uiAttached = attached
            if (!attached) waiting?.second?.complete(HostKeyDecision.UNAVAILABLE)
        }
    }

    /** Dipanggil UI saat pengguna memilih. Jawaban untuk id yang bukan prompt aktif diabaikan. */
    fun resolve(id: Long, decision: HostKeyDecision) {
        val w = synchronized(lock) { waiting } ?: return
        if (w.first == id) w.second.complete(decision)
    }

    override suspend fun confirm(prompt: HostKeyPrompt): HostKeyDecision {
        if (!synchronized(lock) { uiAttached }) return HostKeyDecision.UNAVAILABLE
        return serial.withLock {
            val id = ids.incrementAndGet()
            val deferred = CompletableDeferred<HostKeyDecision>()
            synchronized(lock) {
                if (!uiAttached) return@withLock HostKeyDecision.UNAVAILABLE
                waiting = id to deferred
                _pending.value = PendingHostKeyPrompt(id, prompt)
            }
            try {
                deferred.await()
            } finally {
                // Berlaku juga saat dibatalkan/timeout: prompt hilang dari UI, tidak ada trust diam-diam.
                synchronized(lock) {
                    waiting = null
                    _pending.value = null
                }
            }
        }
    }
}
