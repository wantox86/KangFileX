package com.wantox86.kangfilex.presentation.model

import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ServerTestResult

data class ServerFormState(
    val section: RootNetworkSection,
    val editing: ServerConfig? = null
)

/** Status Test Connection form server; disimpan di ViewModel agar bertahan saat activity di-recreate. */
data class ServerTestState(
    val running: Boolean = false,
    val result: ServerTestResult? = null,
    /** Alasan Simpan ditolak; ikut terhapus saat field berubah, seperti hasil tes. */
    val saveError: String? = null
)

/** Pesan saat host/port/protokol berubah dan secret harus diisi ulang. */
fun secretRetypeMessage(config: ServerConfig): String {
    val action = when {
        config.authType == AuthType.PRIVATE_KEY -> "Pilih ulang file key (dan isi passphrase)"
        config.protocol == ProtocolType.SFTP -> "Ketik ulang password"
        else -> "Ketik ulang password (atau aktifkan Anonymous / Guest)"
    }
    return "Host, port, atau protokol berubah dari yang tersimpan. $action supaya secret lama tidak " +
        "terkirim ke server lain."
}

/**
 * Penanda "secret pernah diisi di form ini". Hanya boolean (aman masuk Bundle); nilai secret tidak pernah disimpan
 * di sini. Secret sengaja hanya di memori, sehingga setelah activity di-recreate penanda dipakai untuk mendeteksi
 * bahwa isinya hilang.
 */
data class EnteredSecretMarks(
    val password: Boolean = false,
    val key: Boolean = false,
    val passphrase: Boolean = false
) {
    fun onPasswordChanged(value: String) = copy(password = value.isNotEmpty())

    fun onPassphraseChanged(value: String) = copy(passphrase = value.isNotEmpty())

    /**
     * Memilih file key TIDAK menyentuh penanda passphrase: setelah recreate field passphrase kosong, dan memilih
     * ulang key tidak boleh menghapus jejak bahwa passphrase belum diisi ulang.
     */
    fun onKeyPicked() = copy(key = true)

    fun isLost(
        anonymous: Boolean,
        usesKey: Boolean,
        password: String,
        keyPresent: Boolean,
        passphrase: String
    ): Boolean = when {
        anonymous -> false
        usesKey -> (key && !keyPresent) || (this.passphrase && passphrase.isEmpty())
        else -> this.password && password.isEmpty()
    }

    fun toBits(): Int = (if (password) 1 else 0) or (if (key) 2 else 0) or (if (passphrase) 4 else 0)

    companion object {
        fun fromBits(bits: Int) = EnteredSecretMarks(bits and 1 != 0, bits and 2 != 0, bits and 4 != 0)
    }
}

/**
 * Teks peringatan secret hilang. [hasStoredSecret] = server yang diedit punya secret tersimpan untuk metode auth
 * yang sedang dipilih.
 */
fun lostSecretWarning(usesKey: Boolean, keyPresent: Boolean, hasStoredSecret: Boolean): String {
    val consequence = when {
        // Key baru sudah dipilih: yang tersimpan adalah key itu, bukan secret lama.
        usesKey && keyPresent -> "Bila dilanjutkan tanpa diisi ulang, key yang dipilih dipakai TANPA passphrase."
        hasStoredSecret -> "Bila dilanjutkan tanpa diisi ulang, yang dipakai adalah secret LAMA yang tersimpan."
        else -> "Bila dilanjutkan tanpa diisi ulang, server tidak memakai secret tersebut."
    }
    return "Password/private key/passphrase yang tadi diisi sudah tidak ada (mis. layar diputar). " +
        "Isi ulang sebelum Test atau Simpan. " + consequence
}
