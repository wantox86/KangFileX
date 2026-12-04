package com.wantox86.kangfilex.data.security

import android.content.Context
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager

/**
 * Penyedia [Aead] berbasis Tink dan Android Keystore.
 *
 * Catatan: Kelas ini khusus Android karena bergantung pada Android Keystore
 * (`android-keystore://...`) dan [AndroidKeysetManager], sehingga tidak diuji di JVM murni.
 */
object TinkAeadProvider {

    private const val KEYSET_NAME = "kangfilex_keyset"
    private const val PREF_FILE_NAME = "kangfilex_keyset_prefs"
    private const val MASTER_KEY_URI = "android-keystore://kangfilex_master_key"

    fun create(context: Context): Aead {
        AeadConfig.register()
        return AndroidKeysetManager.Builder()
            .withSharedPref(context.applicationContext, KEYSET_NAME, PREF_FILE_NAME)
            .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
            .withMasterKeyUri(MASTER_KEY_URI)
            .build()
            .keysetHandle
            .getPrimitive(Aead::class.java)
    }
}
