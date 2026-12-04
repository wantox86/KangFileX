package com.wantox86.kangfilex.domain.vfs

import com.wantox86.kangfilex.domain.model.ServerConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

class VfsProviderRegistry(localProvider: VfsProvider) {

    private val localProviderId: String = localProvider.providerId
    private val lock = Any()
    private val connectMutexes = ConcurrentHashMap<String, Mutex>()
    private val providers = ConcurrentHashMap<String, VfsProvider>().apply {
        put(localProviderId, localProvider)
    }

    private val _connectedServerIds = MutableStateFlow<Set<String>>(emptySet())

    /** providerId yang sedang terdaftar & terhubung sebagai server (tidak termasuk lokal), untuk UI. */
    val connectedServerIds: StateFlow<Set<String>> = _connectedServerIds.asStateFlow()

    /**
     * Daftarkan [provider] ke registry.
     * Mengembalikan provider lama yang tertimpa bila ada dan berbeda instance, atau `null`
     * jika belum ada provider untuk id tersebut atau instance yang sama didaftarkan ulang.
     */
    fun register(provider: VfsProvider): VfsProvider? {
        return synchronized(lock) {
            val existing = providers[provider.providerId]
            if (existing === provider) {
                return@synchronized null
            }
            providers[provider.providerId] = provider
            updateConnectedServerIdsLocked()
            existing
        }
    }

    fun unregister(providerId: String) {
        if (providerId == localProviderId) return
        synchronized(lock) {
            providers.remove(providerId)
            updateConnectedServerIdsLocked()
        }
    }

    fun findProvider(providerId: String): VfsProvider? = providers[providerId]

    fun getProvider(providerId: String): VfsProvider =
        providers[providerId] ?: throw IllegalStateException("Provider '$providerId' tidak terdaftar")

    fun isServerConnected(serverId: String): Boolean =
        serverId != localProviderId && providers.containsKey(serverId)

    /**
     * Buat provider via [factory], jalankan `connect()`, lalu daftarkan jika berhasil.
     * Pemanggilan untuk `config.id` yang sama diserialkan agar tidak terjadi balapan pendaftaran.
     * Bila gagal, panggil `disconnect()` secara best-effort dan provider tidak didaftarkan.
     * Bila `serverId` sudah terdaftar, provider lama diputus dan dihapus dulu.
     */
    suspend fun connectServer(
        config: ServerConfig,
        secret: String?,
        factory: VfsProviderFactory
    ): Result<VfsProvider> {
        val mutex = connectMutexes.getOrPut(config.id) { Mutex() }
        return mutex.withLock {
            if (config.id != localProviderId && providers.containsKey(config.id)) {
                disconnectServer(config.id)
            }

            val provider = try {
                factory.create(config, secret)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                return@withLock Result.failure(sanitizeError(t, secret))
            }

            val connectResult = try {
                provider.connect()
            } catch (ce: CancellationException) {
                disconnectBestEffort(provider)
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }

            if (connectResult.isSuccess) {
                val replaced = register(provider)
                if (replaced != null && replaced !== provider) {
                    disconnectBestEffort(replaced)
                }
                Result.success(provider)
            } else {
                disconnectBestEffort(provider)
                val failure = connectResult.exceptionOrNull()
                    ?: IllegalStateException("Gagal terhubung ke server")
                Result.failure(sanitizeError(failure, secret))
            }
        }
    }

    suspend fun disconnectServer(serverId: String) {
        if (serverId == localProviderId) return
        val provider = findProvider(serverId) ?: return
        try {
            provider.disconnect()
        } catch (ce: CancellationException) {
            unregister(serverId)
            throw ce
        } catch (_: Throwable) {
            // Abaikan error saat memutus koneksi
        }
        unregister(serverId)
    }

    suspend fun disconnectAll() {
        val serverIds = synchronized(lock) {
            providers.keys.filter { it != localProviderId }.toList()
        }
        for (id in serverIds) {
            disconnectServer(id)
        }
    }

    private fun updateConnectedServerIdsLocked() {
        _connectedServerIds.value = providers.keys.filter { it != localProviderId }.toSet()
    }

    private suspend fun disconnectBestEffort(provider: VfsProvider) {
        try {
            provider.disconnect()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Abaikan error pembersihan koneksi yang gagal
        }
    }

    private fun sanitizeError(error: Throwable, secret: String?): Throwable {
        val message = error.message
        if (secret.isNullOrEmpty() || message.isNullOrEmpty() || !message.contains(secret)) {
            return error
        }
        return IllegalStateException(message.replace(secret, "***"))
    }
}
