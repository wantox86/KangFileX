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
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.security.GeneralSecurityException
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
    fun swappedBlobBetweenServersThrowsCredentialUnavailableDueToAssociatedData() {
        vault.putSecret("srv-a", "rahasia-milik-a")
        val blobA = store.get("secret_srv-a")
        assertNotNull(blobA)

        // Salin ciphertext server A ke key server B
        store.put("secret_srv-b", blobA!!)

        assertThrowsCredentialUnavailable {
            vault.getSecret("srv-b")
        }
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
    fun corruptedBlobThrowsCredentialUnavailable() {
        store.put("secret_srv-bad-b64", "!!!bukan-base64-valid!!!")
        assertThrowsCredentialUnavailable {
            vault.getSecret("srv-bad-b64")
        }

        val invalidCiphertext = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4, 5))
        store.put("secret_srv-bad-ct", invalidCiphertext)
        assertThrowsCredentialUnavailable {
            vault.getSecret("srv-bad-ct")
        }
    }

    @Test
    fun lazyCredentialVaultWrapsFactoryFailureAndRecoversWhenFactorySucceeds() {
        var attempts = 0
        var shouldFail = true
        val lazyVault = LazyCredentialVault {
            attempts++
            if (shouldFail) {
                throw GeneralSecurityException("Keystore tidak tersedia")
            }
            vault
        }

        assertThrowsCredentialUnavailable {
            lazyVault.getSecret("srv-lazy")
        }
        assertThrowsCredentialUnavailable {
            lazyVault.putSecret("srv-lazy", "uji-rahasia-lazy")
        }
        assertThrowsCredentialUnavailable {
            lazyVault.deleteSecret("srv-lazy")
        }
        assertEquals(3, attempts)

        shouldFail = false
        lazyVault.putSecret("srv-lazy", "uji-rahasia-lazy")
        assertEquals("uji-rahasia-lazy", lazyVault.getSecret("srv-lazy"))
        lazyVault.deleteSecret("srv-lazy")
        assertNull(lazyVault.getSecret("srv-lazy"))
        assertEquals(4, attempts)
    }

    @Test
    fun lazyCredentialVaultCallsFactoryOnlyOnceOnSuccess() {
        var factoryCalls = 0
        val lazyVault = LazyCredentialVault {
            factoryCalls++
            vault
        }

        assertEquals(0, factoryCalls)
        lazyVault.putSecret("srv-once", "uji-rahasia-sekali")
        assertEquals("uji-rahasia-sekali", lazyVault.getSecret("srv-once"))
        lazyVault.deleteSecret("srv-once")
        assertEquals(1, factoryCalls)
    }

    private fun assertThrowsCredentialUnavailable(block: () -> Unit) {
        try {
            block()
            fail("Diharapkan melempar CredentialUnavailableException")
        } catch (_: CredentialUnavailableException) {
            // Sesuai harapan
        }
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
