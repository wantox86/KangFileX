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

    @Volatile
    private var uiAttached = false

    @Volatile
    private var waiting: Pair<Long, CompletableDeferred<HostKeyDecision>>? = null

    fun setUiAttached(attached: Boolean) {
        uiAttached = attached
    }

    /** Dipanggil UI saat pengguna memilih. Jawaban untuk id yang bukan prompt aktif diabaikan. */
    fun resolve(id: Long, decision: HostKeyDecision) {
        val w = waiting ?: return
        if (w.first == id) w.second.complete(decision)
    }

    override suspend fun confirm(prompt: HostKeyPrompt): HostKeyDecision {
        if (!uiAttached) return HostKeyDecision.UNAVAILABLE
        return serial.withLock {
            if (!uiAttached) return@withLock HostKeyDecision.UNAVAILABLE
            val id = ids.incrementAndGet()
            val deferred = CompletableDeferred<HostKeyDecision>()
            waiting = id to deferred
            _pending.value = PendingHostKeyPrompt(id, prompt)
            try {
                deferred.await()
            } finally {
                // Berlaku juga saat dibatalkan/timeout: prompt hilang dari UI, tidak ada trust diam-diam.
                waiting = null
                _pending.value = null
            }
        }
    }
}
