package com.wantox86.kangfilex.domain.vfs

/**
 * Permintaan konfirmasi host key SSH ke pengguna (TOFU).
 *
 * [fingerprint] berformat OpenSSH `SHA256:<base64 tanpa padding>`.
 * Bila [previousFingerprint] terisi, host ini SUDAH pernah dipercaya dengan key berbeda
 * (host key BERUBAH, potensi serangan MITM) dan UI wajib menampilkan peringatan keras.
 */
data class HostKeyPrompt(
    val host: String,
    val port: Int,
    val keyType: String,
    val fingerprint: String,
    val previousKeyType: String? = null,
    val previousFingerprint: String? = null
) {
    val isChanged: Boolean get() = previousFingerprint != null
}

enum class HostKeyDecision {
    /** Pengguna secara eksplisit mempercayai key (host baru) atau mengganti key lama (host berubah). */
    TRUST,

    /** Pengguna menolak. Default aman. */
    REJECT,

    /** Tidak ada UI yang dapat bertanya (mis. latar belakang) atau permintaan kedaluwarsa: ditolak (fail-closed). */
    UNAVAILABLE
}

fun interface HostKeyConfirmer {
    suspend fun confirm(prompt: HostKeyPrompt): HostKeyDecision
}

/** Confirmer fail-closed: tidak pernah mempercayai apa pun. Dipakai bila tidak ada UI. */
object RejectingHostKeyConfirmer : HostKeyConfirmer {
    override suspend fun confirm(prompt: HostKeyPrompt): HostKeyDecision = HostKeyDecision.UNAVAILABLE
}
