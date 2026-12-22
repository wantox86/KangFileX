package com.wantox86.kangfilex.data.ssh

import com.wantox86.kangfilex.domain.vfs.HostKeyConfirmer
import com.wantox86.kangfilex.domain.vfs.HostKeyDecision
import com.wantox86.kangfilex.domain.vfs.HostKeyPrompt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/** Prompt host key yang sedang menunggu jawaban UI. [id] unik agar jawaban basi tidak salah sasaran. */
data class PendingHostKeyPrompt(val id: Long, val prompt: HostKeyPrompt)

/**
 * Jembatan konfirmasi TOFU antara lapisan koneksi (thread I/O) dan UI. Hidup selama proses (di `AppContainer`);
 * data prompt ada di sini (bukan di Compose), jadi setelah activity di-recreate (rotasi) dialog muncul lagi
 * dengan data yang sama. Agar rotasi tidak membatalkan prompt, "UI lepas" ([setUiAttached] false) berlaku
 * setelah masa tenggang: singkat ([detachGraceMs]) bila UI benar-benar pergi, lebih panjang ([recreateGraceMs]) bila
 * activity sedang di-recreate karena perubahan konfigurasi. Attach ulang di dalam masa itu membatalkannya.
 *
 * FAIL-CLOSED: bila UI tidak terpasang saat permintaan datang, permintaan langsung dijawab
 * [HostKeyDecision.UNAVAILABLE] tanpa pernah mempercayai apa pun. Jawaban TRUST hanya datang dari [resolve]
 * (aksi pengguna di UI untuk prompt aktif); tak ada jalur trust implisit. Prompt dijawab satu per satu.
 */
class HostKeyPromptCoordinator(
    private val detachGraceMs: Long = DETACH_GRACE_MS,
    private val recreateGraceMs: Long = RECREATE_GRACE_MS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) : HostKeyConfirmer {

    private val ids = AtomicLong(0)
    private val serial = Mutex()
    private val _pending = MutableStateFlow<PendingHostKeyPrompt?>(null)
    val pending: StateFlow<PendingHostKeyPrompt?> = _pending.asStateFlow()

    // Satu lock untuk (uiAttached, waiting) agar "UI lepas" dan "prompt didaftarkan" tak bisa saling menyalip.
    private val lock = Any()
    private var uiAttached = false
    private var detachPending = false
    private var detachGen = 0L
    private var waiting: Pair<Long, CompletableDeferred<HostKeyDecision>>? = null

    /**
     * UI memberi tahu apakah ia tampil (>= STARTED). Saat berubah menjadi false (app ke latar belakang/layar mati/
     * UI dilepas) dan TIDAK attach lagi dalam masa tenggang ([recreateGraceMs] bila [recreating], yaitu
     * `Activity.isChangingConfigurations`; selain itu [detachGraceMs]), prompt AKTIF dijawab [HostKeyDecision.UNAVAILABLE] dan antrean menyusul (tiap permintaan antre memeriksa
     * ulang [uiAttached]) sehingga thread I/O yang menunggu tidak tertahan dan tidak ada trust. Dengan
     * masa tenggang <= 0 pelepasan berlaku seketika.
     */
    fun setUiAttached(attached: Boolean, recreating: Boolean = false) {
        synchronized(lock) {
            if (attached) {
                detachGen++ // batalkan detach tertunda
                detachPending = false
                uiAttached = true
                return
            }
            if (!uiAttached || detachPending) return // sudah lepas / sudah dijadwalkan: jangan perpanjang masa tenggang
            val graceMs = if (recreating) recreateGraceMs else detachGraceMs
            if (graceMs <= 0) {
                detachNow()
                return
            }
            detachPending = true
            val gen = ++detachGen
            scope.launch {
                delay(graceMs)
                synchronized(lock) {
                    if (gen != detachGen) return@synchronized // UI attach ulang saat menunggu
                    detachNow()
                }
            }
        }
    }

    private fun detachNow() {
        detachPending = false
        uiAttached = false
        waiting?.second?.complete(HostKeyDecision.UNAVAILABLE)
    }

    /** Dipanggil UI saat pengguna memilih. Jawaban untuk id yang bukan prompt aktif diabaikan. */
    fun resolve(id: Long, decision: HostKeyDecision) {
        val w = synchronized(lock) { waiting } ?: return
        if (w.first == id) w.second.complete(decision)
    }

    companion object {
        /** Masa tenggang sebelum "UI lepas" berlaku saat UI benar-benar pergi (ke latar belakang/layar mati). */
        const val DETACH_GRACE_MS = 800L

        /** Masa tenggang saat activity di-recreate (relaunch terukur 1,7-2,8 s di emulator); lewat dari ini ditolak. */
        const val RECREATE_GRACE_MS = 10_000L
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
