package com.wantox86.kangfilex.data.repository

import com.wantox86.kangfilex.data.db.ServerDao
import com.wantox86.kangfilex.data.db.toConfig
import com.wantox86.kangfilex.data.db.toEntity
import com.wantox86.kangfilex.data.net.HostNames
import com.wantox86.kangfilex.data.security.CredentialUnavailableException
import com.wantox86.kangfilex.data.security.CredentialVault
import com.wantox86.kangfilex.domain.model.ServerConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.UUID

/** Simpan ditolak: endpoint berubah sehingga secret lama tidak boleh dipertahankan; harus diisi ulang. */
class SecretRetypeRequiredException : Exception()

class ServerRepository(
    private val dao: ServerDao,
    private val vault: CredentialVault,
    private val nowMillis: () -> Long = System::currentTimeMillis
) {
    fun observeServers(): Flow<List<ServerConfig>> =
        dao.observeAll().map { entities -> entities.mapNotNull { it.toConfig() } }

    suspend fun getServers(): List<ServerConfig> =
        dao.getAll().mapNotNull { it.toConfig() }

    suspend fun getServer(id: String): ServerConfig? =
        dao.getById(id)?.toConfig()

    /**
     * Simpan metadata ke Room dan secret ke vault.
     *
     * - `password == null` mempertahankan secret yang sudah ada, KECUALI host/port/protokol berubah: maka
     *   [SecretRetypeRequiredException] dilempar dan tidak ada yang ditulis.
     * - `config.anonymous == true` menghapus secret dari vault.
     * - `createdAt` dipertahankan dari data lama jika id sudah ada; untuk data baru dengan
     *   `createdAt == 0L`, diisi waktu saat ini. `updatedAt` selalu diperbarui.
     */
    suspend fun save(config: ServerConfig, password: String?): ServerConfig {
        val now = nowMillis()
        val existing = dao.getById(config.id)
        if (requiresSecretRetype(config, password)) throw SecretRetypeRequiredException()
        val resolvedCreatedAt = when {
            existing != null -> existing.createdAt
            config.createdAt != 0L -> config.createdAt
            else -> now
        }
        val finalConfig = config.copy(
            createdAt = resolvedCreatedAt,
            updatedAt = now
        )
        val secretWritten = !finalConfig.anonymous && password != null
        if (finalConfig.anonymous) {
            try {
                vault.deleteSecret(finalConfig.id)
            } catch (_: CredentialUnavailableException) {
                // Mode anonymous tidak menggunakan secret; lanjut simpan metadata server.
            }
        } else if (password != null) {
            vault.putSecret(finalConfig.id, password)
        }
        try {
            dao.upsert(finalConfig.toEntity())
        } catch (t: Throwable) {
            // Server BARU: secret yang barusan ditulis jadi yatim bila baris Room gagal. Edit server
            // lama: secret lama sudah tertimpa, tapi jangan dihapus (server masih ada di Room).
            if (existing == null && secretWritten) {
                try {
                    vault.deleteSecret(finalConfig.id)
                } catch (cleanup: Throwable) {
                    t.addSuppressed(cleanup) // best-effort; error asli tetap dilempar
                }
            }
            throw t
        }
        return finalConfig
    }

    /**
     * True bila [config] mengarah ke endpoint (protokol, host, port) yang berbeda dari yang tersimpan, ada
     * secret tersimpan, dan [newSecret] kosong. Secret tersimpan tidak boleh dipakai untuk endpoint itu.
     * Secret yang tidak bisa dibuka tetap dianggap ada.
     */
    suspend fun requiresSecretRetype(config: ServerConfig, newSecret: String?): Boolean {
        if (config.anonymous || !newSecret.isNullOrBlank()) return false
        val saved = dao.getById(config.id)?.toConfig() ?: return false
        if (sameEndpoint(saved, config)) return false
        return try {
            vault.getSecret(config.id) != null
        } catch (_: CredentialUnavailableException) {
            true
        }
    }

    private fun sameEndpoint(a: ServerConfig, b: ServerConfig): Boolean {
        fun host(c: ServerConfig) = c.host.trim().let { HostNames.toAscii(it) ?: it }.lowercase()
        fun port(c: ServerConfig) = if (c.port > 0) c.port else c.protocol.defaultPort
        return a.protocol == b.protocol && port(a) == port(b) && host(a) == host(b)
    }

    /**
     * Mengembalikan secret tersimpan, atau `null` bila memang tidak ada secret tersimpan.
     * Melempar [CredentialUnavailableException] bila secret ada tapi tidak bisa dibuka.
     */
    fun getPassword(serverId: String): String? = vault.getSecret(serverId)

    suspend fun delete(serverId: String) {
        dao.deleteById(serverId)
        try {
            vault.deleteSecret(serverId)
        } catch (_: CredentialUnavailableException) {
            // Abaikan kegagalan vault agar penghapusan server tetap berhasil.
        }
    }

    companion object {
        fun newId(): String = UUID.randomUUID().toString()
    }
}
