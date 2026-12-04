package com.wantox86.kangfilex.data.repository

import com.wantox86.kangfilex.data.db.ServerDao
import com.wantox86.kangfilex.data.db.toConfig
import com.wantox86.kangfilex.data.db.toEntity
import com.wantox86.kangfilex.data.security.CredentialUnavailableException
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
