package com.wantox86.kangfilex.data.repository

import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.aead.AeadConfig
import com.wantox86.kangfilex.data.db.ServerDao
import com.wantox86.kangfilex.data.db.ServerEntity
import com.wantox86.kangfilex.data.db.toConfig
import com.wantox86.kangfilex.data.db.toEntity
import com.wantox86.kangfilex.data.security.AeadCredentialVault
import com.wantox86.kangfilex.data.security.CredentialUnavailableException
import com.wantox86.kangfilex.data.security.CredentialVault
import com.wantox86.kangfilex.data.security.SecretBlobStore
import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class ServerRepositoryTest {

    private lateinit var dao: FakeServerDao
    private lateinit var vault: AeadCredentialVault
    private var currentTime: Long = 1_000L
    private lateinit var repository: ServerRepository

    @Before
    fun setUp() {
        AeadConfig.register()
        val aead = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
            .getPrimitive(Aead::class.java)
        dao = FakeServerDao()
        vault = AeadCredentialVault(aead, InMemoryBlobStore())
        currentTime = 1_000L
        repository = ServerRepository(dao = dao, vault = vault, nowMillis = { currentTime })
    }

    @Test
    fun saveNewServerRemovesOrphanSecretWhenUpsertFails() = runTest {
        dao.upsertFailure = IllegalStateException("db gagal")
        val config = sampleSmbConfig(id = "srv-new", label = "Baru")

        try {
            repository.save(config, password = "uji-password-yatim")
            fail("save seharusnya melempar ulang kegagalan upsert")
        } catch (e: IllegalStateException) {
            assertEquals("db gagal", e.message)
        }

        assertNull(repository.getPassword("srv-new"))
        assertNull(dao.getById("srv-new"))
    }

    @Test
    fun saveExistingServerKeepsSecretWhenUpsertFails() = runTest {
        val config = sampleSmbConfig(id = "srv-lama", label = "Lama")
        repository.save(config, password = "uji-password-lama")

        dao.upsertFailure = IllegalStateException("db gagal")
        try {
            repository.save(config.copy(label = "Lama Diedit"), password = "uji-password-baru")
            fail("save seharusnya melempar ulang kegagalan upsert")
        } catch (_: IllegalStateException) {
            // diharapkan
        }

        // Secret tidak dihapus (server lama masih ada di Room); isinya sudah tertimpa nilai baru.
        assertNotNull(repository.getPassword("srv-lama"))
        assertEquals("Lama", dao.getById("srv-lama")?.label)
    }

    @Test
    fun saveAndGetServersReturnsSavedMetadata() = runTest {
        val config = sampleSmbConfig(id = "srv-1", label = "NAS Rumah")

        val saved = repository.save(config, password = "uji-password-1")
        val all = repository.getServers()

        assertEquals(1, all.size)
        assertEquals(saved, all.single())
        assertEquals(saved, repository.getServer("srv-1"))
    }

    @Test
    fun passwordIsStoredInVaultAndNeverPresentInRoomEntity() = runTest {
        val testPassword = "rahasia-uji-vault-only"
        val config = sampleSmbConfig(id = "srv-sec", label = "Server Aman")

        repository.save(config, password = testPassword)

        assertEquals(testPassword, repository.getPassword("srv-sec"))

        val forbiddenTokens = listOf("password", "secret", "passphrase", "key")
        val suspiciousFields = ServerEntity::class.java.declaredFields.filter { field ->
            val lower = field.name.lowercase()
            forbiddenTokens.any { token -> lower.contains(token) }
        }
        assertTrue(suspiciousFields.isEmpty())

        val storedEntity = dao.getById("srv-sec")
        assertNotNull(storedEntity)
        assertFalse(storedEntity.toString().contains(testPassword))
    }

    @Test
    fun saveWithNullPasswordPreservesExistingSecret() = runTest {
        val initialSecret = "rahasia-awal"
        val config = sampleSmbConfig(id = "srv-keep", label = "Awal")
        repository.save(config, password = initialSecret)

        currentTime = 2_000L
        repository.save(config.copy(label = "Diperbarui"), password = null)

        assertEquals("Diperbarui", repository.getServer("srv-keep")?.label)
        assertEquals(initialSecret, repository.getPassword("srv-keep"))
    }

    @Test
    fun saveWithAnonymousTrueDeletesExistingSecret() = runTest {
        val config = sampleSmbConfig(id = "srv-anon", label = "Public Share")
        repository.save(config, password = "rahasia-sementara")
        assertNotNull(repository.getPassword("srv-anon"))

        currentTime = 2_500L
        repository.save(config.copy(anonymous = true, authType = AuthType.ANONYMOUS), password = "ignored")

        assertNull(repository.getPassword("srv-anon"))
        assertTrue(repository.getServer("srv-anon")?.anonymous == true)
    }

    @Test
    fun deleteRemovesBothDaoRowAndVaultSecret() = runTest {
        val config = sampleSmbConfig(id = "srv-del", label = "Hapus Saya")
        repository.save(config, password = "rahasia-hapus")

        repository.delete("srv-del")

        assertNull(repository.getServer("srv-del"))
        assertTrue(repository.getServers().isEmpty())
        assertNull(repository.getPassword("srv-del"))
    }

    @Test
    fun savePreservesCreatedAtAndUpdatesUpdatedAt() = runTest {
        currentTime = 10_000L
        val first = repository.save(sampleSmbConfig(id = "srv-ts", label = "V1"), password = "p1")
        assertEquals(10_000L, first.createdAt)
        assertEquals(10_000L, first.updatedAt)

        currentTime = 25_000L
        val second = repository.save(
            first.copy(label = "V2", createdAt = 0L),
            password = null
        )
        assertEquals(10_000L, second.createdAt)
        assertEquals(25_000L, second.updatedAt)
    }

    @Test
    fun entityAndConfigRoundTripPreservesAllFields() {
        val original = ServerConfig(
            id = "srv-rt",
            label = "FTP Kantor",
            protocol = ProtocolType.FTPES,
            host = "ftp.kantor.local",
            port = 2121,
            rootPath = "/pub/docs",
            username = "budi",
            authType = AuthType.PASSWORD,
            shareName = null,
            passiveMode = false,
            domain = "WORKGROUP",
            anonymous = false,
            createdAt = 12345L,
            updatedAt = 67890L
        )

        val roundTripped = original.toEntity().toConfig()
        assertEquals(original, roundTripped)
    }

    @Test
    fun invalidProtocolEnumInDaoIsFilteredOut() = runTest {
        val valid = sampleSmbConfig(id = "srv-ok", label = "Valid")
        repository.save(valid, password = null)

        val invalidEntity = ServerEntity(
            id = "srv-bad",
            label = "Tidak Valid",
            protocol = "UNKNOWN_PROTOCOL",
            host = "10.0.0.2",
            port = 1234,
            rootPath = "/",
            username = null,
            authType = AuthType.PASSWORD.name,
            shareName = null,
            domain = null,
            anonymous = false,
            passiveMode = true,
            createdAt = 1L,
            updatedAt = 1L
        )
        dao.upsert(invalidEntity)

        assertNull(repository.getServer("srv-bad"))
        assertEquals(listOf("srv-ok"), repository.getServers().map { it.id })
        assertEquals(listOf("srv-ok"), repository.observeServers().first().map { it.id })
    }

    @Test
    fun saveThrowsAndDoesNotWriteDaoRowWhenVaultPutSecretFails() = runTest {
        val failingVault = FailingCredentialVault(failPut = true)
        val repoWithFailingVault = ServerRepository(
            dao = dao,
            vault = failingVault,
            nowMillis = { currentTime }
        )
        val config = sampleSmbConfig(id = "srv-fail-put", label = "Vault Gagal")

        try {
            repoWithFailingVault.save(config, password = "uji-password-gagal")
            fail("Diharapkan melempar CredentialUnavailableException")
        } catch (_: CredentialUnavailableException) {
            // Sesuai harapan
        }

        assertNull(repoWithFailingVault.getServer("srv-fail-put"))
        assertTrue(repoWithFailingVault.getServers().isEmpty())
    }

    @Test
    fun deleteSucceedsEvenWhenVaultDeleteSecretThrows() = runTest {
        val failingVault = FailingCredentialVault(failDelete = true)
        val repoWithFailingVault = ServerRepository(
            dao = dao,
            vault = failingVault,
            nowMillis = { currentTime }
        )
        val config = sampleSmbConfig(id = "srv-fail-del", label = "Tetap Terhapus")
        repoWithFailingVault.save(config, password = "uji-password-hapus")
        assertNotNull(repoWithFailingVault.getServer("srv-fail-del"))

        repoWithFailingVault.delete("srv-fail-del")

        assertNull(repoWithFailingVault.getServer("srv-fail-del"))
        assertTrue(repoWithFailingVault.getServers().isEmpty())
    }

    private class FailingCredentialVault(
        private val failPut: Boolean = false,
        private val failDelete: Boolean = false
    ) : CredentialVault {
        private val secrets = mutableMapOf<String, String>()

        override fun putSecret(serverId: String, secret: String) {
            if (failPut) throw CredentialUnavailableException()
            secrets[serverId] = secret
        }

        override fun getSecret(serverId: String): String? = secrets[serverId]

        override fun deleteSecret(serverId: String) {
            if (failDelete) throw CredentialUnavailableException()
            secrets.remove(serverId)
        }
    }

    private fun sampleSmbConfig(id: String, label: String): ServerConfig = ServerConfig(
        id = id,
        label = label,
        protocol = ProtocolType.SMB,
        host = "192.168.1.10",
        port = 445,
        rootPath = "/",
        username = "user",
        authType = AuthType.PASSWORD,
        shareName = "Data",
        domain = "WORKGROUP"
    )

    private class InMemoryBlobStore : SecretBlobStore {
        private val map = mutableMapOf<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }

        override fun remove(key: String) {
            map.remove(key)
        }
    }

    private class FakeServerDao : ServerDao {
        private val state = MutableStateFlow<Map<String, ServerEntity>>(emptyMap())

        override fun observeAll(): Flow<List<ServerEntity>> =
            state.map { map ->
                map.values.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
            }

        override suspend fun getAll(): List<ServerEntity> =
            state.value.values.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })

        override suspend fun getById(id: String): ServerEntity? = state.value[id]

        var upsertFailure: Throwable? = null

        override suspend fun upsert(entity: ServerEntity) {
            upsertFailure?.let { throw it }
            state.value = state.value + (entity.id to entity)
        }

        override suspend fun deleteById(id: String) {
            state.value = state.value - id
        }
    }
}
