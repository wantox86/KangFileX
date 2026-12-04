package com.wantox86.kangfilex.data.security

import android.content.Context
import android.content.SharedPreferences

/**
 * Implementasi [SecretBlobStore] berbasis [SharedPreferences] yang hanya menyimpan
 * ciphertext hasil enkripsi AEAD dalam format Base64.
 */
class SharedPrefsSecretBlobStore(context: Context) : SecretBlobStore {

    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    override fun get(key: String): String? = prefs.getString(key, null)

    override fun put(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    companion object {
        const val PREFS_NAME = "kangfilex_vault_blobs"
    }
}
