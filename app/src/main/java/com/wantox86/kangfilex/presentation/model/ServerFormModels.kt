package com.wantox86.kangfilex.presentation.model

import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ServerTestResult

data class ServerFormState(
    val section: RootNetworkSection,
    val editing: ServerConfig? = null
)

/** Status Test Connection form server; disimpan di ViewModel agar bertahan saat activity di-recreate. */
data class ServerTestState(
    val running: Boolean = false,
    val result: ServerTestResult? = null
)

/**
 * True bila secret yang pernah diisi di form sudah tidak ada lagi (activity di-recreate: secret sengaja hanya di
 * memori, tidak pernah masuk Bundle). Parameter `*Entered` hanyalah penanda boolean yang aman disimpan.
 */
fun isEnteredSecretLost(
    anonymous: Boolean,
    usesKey: Boolean,
    passwordEntered: Boolean,
    password: String,
    keyEntered: Boolean,
    keyPresent: Boolean,
    passphraseEntered: Boolean,
    passphrase: String
): Boolean = when {
    anonymous -> false
    usesKey -> (keyEntered && !keyPresent) || (passphraseEntered && passphrase.isEmpty())
    else -> passwordEntered && password.isEmpty()
}
