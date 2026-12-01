package com.wantox86.kangfilex.data.repository

import com.wantox86.kangfilex.data.db.ServerDao
import com.wantox86.kangfilex.data.db.toConfig
import com.wantox86.kangfilex.data.db.toEntity
import com.wantox86.kangfilex.data.security.CredentialVault
import com.wantox86.kangfilex.domain.model.ServerConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.UUID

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
     * - `password == null` mempertahankan secret yang sudah ada.
     * - `config.anonymous == true` menghapus secret dari vault.
     * - `createdAt` dipertahankan dari data lama jika id sudah ada; untuk data baru dengan
     *   `createdAt == 0L`, diisi waktu saat ini. `updatedAt` selalu diperbarui.
     */
    suspend fun save(config: ServerConfig, password: String?): ServerConfig {
        val now = nowMillis()
        val existing = dao.getById(config.id)
        val resolvedCreatedAt = when {
            existing != null -> existing.createdAt
            config.createdAt != 0L -> config.createdAt
            else -> now
        }
        val finalConfig = config.copy(
            createdAt = resolvedCreatedAt,
            updatedAt = now
        )
        dao.upsert(finalConfig.toEntity())
        if (finalConfig.anonymous) {
            vault.deleteSecret(finalConfig.id)
        } else if (password != null) {
            vault.putSecret(finalConfig.id, password)
        }
        return finalConfig
    }

    /** Mengembalikan secret tersimpan, atau null bila anonymous / tidak ada. */
    fun getPassword(serverId: String): String? = vault.getSecret(serverId)

    suspend fun delete(serverId: String) {
        dao.deleteById(serverId)
        vault.deleteSecret(serverId)
    }

    companion object {
        fun newId(): String = UUID.randomUUID().toString()
    }
}
