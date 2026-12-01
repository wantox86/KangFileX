package com.wantox86.kangfilex.data.security

import com.google.crypto.tink.Aead
import java.security.GeneralSecurityException
import java.util.Base64

interface CredentialVault {
    fun putSecret(serverId: String, secret: String)
    fun getSecret(serverId: String): String?
    fun deleteSecret(serverId: String)
}

interface SecretBlobStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

class AeadCredentialVault(
    private val aead: Aead,
    private val store: SecretBlobStore
) : CredentialVault {

    override fun putSecret(serverId: String, secret: String) {
        val ciphertext = aead.encrypt(
            secret.toByteArray(Charsets.UTF_8),
            serverId.toByteArray(Charsets.UTF_8)
        )
        val encoded = Base64.getEncoder().encodeToString(ciphertext)
        store.put(blobKey(serverId), encoded)
    }

    override fun getSecret(serverId: String): String? {
        val encoded = store.get(blobKey(serverId)) ?: return null
        return try {
            val ciphertext = Base64.getDecoder().decode(encoded)
            val plaintext = aead.decrypt(ciphertext, serverId.toByteArray(Charsets.UTF_8))
            String(plaintext, Charsets.UTF_8)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    override fun deleteSecret(serverId: String) {
        store.remove(blobKey(serverId))
    }

    private fun blobKey(serverId: String): String = "$KEY_PREFIX$serverId"

    companion object {
        private const val KEY_PREFIX = "secret_"
    }
}
