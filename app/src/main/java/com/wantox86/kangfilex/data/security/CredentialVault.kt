package com.wantox86.kangfilex.data.security

import com.google.crypto.tink.Aead
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.Base64

class CredentialUnavailableException(
    cause: Throwable? = null
) : IOException("Kunci enkripsi tidak bisa dibuka, masukkan ulang password", cause)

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
        val ciphertext = try {
            aead.encrypt(
                secret.toByteArray(Charsets.UTF_8),
                serverId.toByteArray(Charsets.UTF_8)
            )
        } catch (e: GeneralSecurityException) {
            throw CredentialUnavailableException(e)
        }
        val encoded = Base64.getEncoder().encodeToString(ciphertext)
        store.put(blobKey(serverId), encoded)
    }

    override fun getSecret(serverId: String): String? {
        val encoded = store.get(blobKey(serverId)) ?: return null
        return try {
            val ciphertext = Base64.getDecoder().decode(encoded)
            val plaintext = aead.decrypt(ciphertext, serverId.toByteArray(Charsets.UTF_8))
            String(plaintext, Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            throw CredentialUnavailableException(e)
        } catch (e: IllegalArgumentException) {
            throw CredentialUnavailableException(e)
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

class LazyCredentialVault(
    private val factory: () -> CredentialVault
) : CredentialVault {

    @Volatile
    private var delegate: CredentialVault? = null

    private fun getOrCreate(): CredentialVault {
        delegate?.let { return it }
        return synchronized(this) {
            delegate?.let { return@synchronized it }
            val created = try {
                factory()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: CredentialUnavailableException) {
                throw e
            } catch (e: Exception) {
                throw CredentialUnavailableException(e)
            }
            delegate = created
            created
        }
    }

    override fun putSecret(serverId: String, secret: String) {
        getOrCreate().putSecret(serverId, secret)
    }

    override fun getSecret(serverId: String): String? =
        getOrCreate().getSecret(serverId)

    override fun deleteSecret(serverId: String) {
        getOrCreate().deleteSecret(serverId)
    }
}
