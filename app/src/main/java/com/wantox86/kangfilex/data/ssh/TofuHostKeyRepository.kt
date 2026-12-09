package com.wantox86.kangfilex.data.ssh

import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.UserInfo
import com.wantox86.kangfilex.domain.vfs.HostKeyConfirmer
import com.wantox86.kangfilex.domain.vfs.HostKeyDecision
import com.wantox86.kangfilex.domain.vfs.HostKeyPrompt
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Alasan verifikasi host key gagal; dibaca pemanggil setelah JSch melempar exception. */
enum class HostKeyFailure { REJECTED_NEW, REJECTED_CHANGED, UNVERIFIED, WEAK_KEY }

/**
 * `HostKeyRepository` JSch dengan semantik TOFU, FAIL-CLOSED.
 *
 * Instance dibuat per koneksi untuk satu (host, port). Dipakai bersama `StrictHostKeyChecking=yes`
 * sehingga JSch TIDAK pernah menambah key sendiri: key hanya diterima bila [check] mengembalikan
 * [HostKeyRepository.OK], dan itu hanya terjadi bila
 *  - fingerprint cocok dengan entri tersimpan (host, port, keyType), atau
 *  - pengguna memilih [HostKeyDecision.TRUST] secara eksplisit lewat [confirmer].
 * Semua jalur lain (ditolak, UI tak tersedia, timeout, exception, tipe key lemah) -> bukan OK.
 *
 * [check] BLOCKING dan harus dipanggil dari thread I/O (bukan main thread).
 */
class TofuHostKeyRepository(
    host: String,
    private val port: Int,
    private val store: KnownHostStore,
    private val confirmer: HostKeyConfirmer,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val promptTimeoutMillis: Long = PROMPT_TIMEOUT_MILLIS
) : HostKeyRepository {

    private val host: String = host.trim().lowercase()

    @Volatile
    var failure: HostKeyFailure? = null
        private set

    /** True bila user baru saja men-trust key pada koneksi ini (untuk pesan 'coba lagi' bila koneksi lalu putus). */
    @Volatile
    var trustedByUser: Boolean = false
        private set

    override fun check(host: String, key: ByteArray?): Int {
        failure = null
        return try {
            decide(key)
        } catch (t: Throwable) {
            // Fail-closed untuk apa pun yang tak terduga (termasuk interrupt/cancel saat menunggu UI).
            if (t is InterruptedException) Thread.currentThread().interrupt()
            failure = failure ?: HostKeyFailure.UNVERIFIED
            HostKeyRepository.CHANGED
        }
    }

    private fun decide(blob: ByteArray?): Int {
        if (blob == null || blob.isEmpty()) return fail(HostKeyFailure.UNVERIFIED)
        val keyType = HostKeyFingerprint.keyType(blob)
        if (keyType == null || keyType !in HostKeyFingerprint.ALLOWED_KEY_TYPES) {
            return fail(HostKeyFailure.WEAK_KEY)
        }
        val rsaBits = HostKeyFingerprint.rsaBits(blob)
        if (keyType == "ssh-rsa" && (rsaBits == null || rsaBits < HostKeyFingerprint.MIN_RSA_BITS)) {
            return fail(HostKeyFailure.WEAK_KEY)
        }
        val fingerprint = HostKeyFingerprint.sha256(blob)
        val known = store.findByHostPort(host, port)

        val sameType = known.firstOrNull { it.keyType == keyType }
        if (sameType != null && HostKeyFingerprint.matches(sameType.fingerprintSha256, fingerprint)) {
            return HostKeyRepository.OK
        }

        // Host sudah dikenal tapi key berbeda (atau tipe key lain dari yang dipercaya) -> perlakukan sebagai BERUBAH.
        val previous = sameType ?: known.firstOrNull()
        val prompt = HostKeyPrompt(
            host = host,
            port = port,
            keyType = keyType,
            fingerprint = fingerprint,
            previousKeyType = previous?.keyType,
            previousFingerprint = previous?.fingerprintSha256
        )
        val decision = askUser(prompt)
        return when (decision) {
            HostKeyDecision.TRUST -> {
                store.replaceAll(
                    KnownHost(
                        host = host,
                        port = port,
                        keyType = keyType,
                        fingerprintSha256 = fingerprint,
                        trustedAt = nowMillis()
                    )
                )
                trustedByUser = true
                HostKeyRepository.OK
            }
            HostKeyDecision.REJECT ->
                fail(if (prompt.isChanged) HostKeyFailure.REJECTED_CHANGED else HostKeyFailure.REJECTED_NEW)
            HostKeyDecision.UNAVAILABLE -> fail(HostKeyFailure.UNVERIFIED, prompt.isChanged)
        }
    }

    private fun askUser(prompt: HostKeyPrompt): HostKeyDecision =
        try {
            runBlocking { withTimeout(promptTimeoutMillis) { confirmer.confirm(prompt) } }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            HostKeyDecision.UNAVAILABLE
        }

    private fun fail(reason: HostKeyFailure, changed: Boolean = false): Int {
        failure = reason
        return if (changed || reason == HostKeyFailure.REJECTED_CHANGED) {
            HostKeyRepository.CHANGED
        } else {
            HostKeyRepository.NOT_INCLUDED
        }
    }

    /** Urutan tipe key yang diprioritaskan untuk negosiasi: tipe yang sudah dipercaya didahulukan. */
    fun trustedKeyTypes(): List<String> = store.findByHostPort(host, port).map { it.keyType }

    // JSch tidak boleh menambah/menghapus key sendiri: semua mutasi lewat UI/TOFU. No-op sengaja.
    override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit
    override fun remove(host: String?, type: String?) = Unit
    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
    override fun getKnownHostsRepositoryID(): String = "kangfilex-tofu"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()

    companion object {
        /**
         * Batas menunggu jawaban user. Sengaja DI BAWAH LoginGraceTime default OpenSSH (120 s) supaya server belum
         * menutup koneksi saat user menekan Trust. Test Connection (150 s) harus tetap lebih besar dari ini.
         */
        const val PROMPT_TIMEOUT_MILLIS = 90_000L
    }
}
