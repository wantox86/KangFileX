package com.wantox86.kangfilex.data.security

import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.aead.AeadConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.Base64

/**
 * Unit test JVM murni untuk [AeadCredentialVault] menggunakan primitif AEAD Tink nyata.
 *
 * Catatan batas pengujian: Android Keystore dan [com.google.crypto.tink.integration.android.AndroidKeysetManager]
 * di [TinkAeadProvider] tidak tersedia pada lingkungan JVM murni sehingga tidak diuji di sini.
 */
class CredentialVaultTest {

    private lateinit var store: InMemorySecretBlobStore
    private lateinit var vault: AeadCredentialVault

    @Before
    fun setUp() {
        AeadConfig.register()
        val aead = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
            .getPrimitive(Aead::class.java)
        store = InMemorySecretBlobStore()
        vault = AeadCredentialVault(aead, store)
    }

    @Test
    fun roundtripEncryptsAndDecryptsSecret() {
        val secret = "kfx-test-secret-01"
        vault.putSecret("srv-1", secret)

        assertEquals(secret, vault.getSecret("srv-1"))
    }

    @Test
    fun secretsForDifferentServersAreIsolated() {
        val secretA = "alpha-token-123"
        val secretB = "beta-token-456"

        vault.putSecret("srv-a", secretA)
        vault.putSecret("srv-b", secretB)

        val readA = vault.getSecret("srv-a")
        val readB = vault.getSecret("srv-b")
        assertEquals(secretA, readA)
        assertEquals(secretB, readB)
        assertNotEquals(readA, readB)
    }

    @Test
    fun storedCiphertextDoesNotContainPlaintext() {
        val secret = "super-rahasia-tidak-boleh-plaintext"
        vault.putSecret("srv-plain", secret)

        val storedBlob = store.get("secret_srv-plain")
        assertNotNull(storedBlob)
        assertFalse(storedBlob!!.contains(secret))
    }

    @Test
    fun swappedBlobBetweenServersReturnsNullDueToAssociatedData() {
        vault.putSecret("srv-a", "rahasia-milik-a")
        val blobA = store.get("secret_srv-a")
        assertNotNull(blobA)

        // Salin ciphertext server A ke key server B
        store.put("secret_srv-b", blobA!!)

        assertNull(vault.getSecret("srv-b"))
    }

    @Test
    fun deleteSecretRemovesStoredSecret() {
        vault.putSecret("srv-del", "akan-dihapus")
        assertNotNull(vault.getSecret("srv-del"))

        vault.deleteSecret("srv-del")

        assertNull(vault.getSecret("srv-del"))
        assertNull(store.get("secret_srv-del"))
    }

    @Test
    fun getSecretForUnknownIdReturnsNull() {
        assertNull(vault.getSecret("tidak-ada"))
    }

    @Test
    fun corruptedBlobReturnsNullWithoutThrowing() {
        store.put("secret_srv-bad-b64", "!!!bukan-base64-valid!!!")
        assertNull(vault.getSecret("srv-bad-b64"))

        val invalidCiphertext = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4, 5))
        store.put("secret_srv-bad-ct", invalidCiphertext)
        assertNull(vault.getSecret("srv-bad-ct"))
    }

    private class InMemorySecretBlobStore : SecretBlobStore {
        private val data = mutableMapOf<String, String>()

        override fun get(key: String): String? = data[key]

        override fun put(key: String, value: String) {
            data[key] = value
        }

        override fun remove(key: String) {
            data.remove(key)
        }
    }
}
