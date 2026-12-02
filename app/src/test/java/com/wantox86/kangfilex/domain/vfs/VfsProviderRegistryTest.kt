package com.wantox86.kangfilex.domain.vfs

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.VfsFile
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class VfsProviderRegistryTest {

    @Test
    fun registerFindGetAndUnregisterProvider() {
        val local = FakeVfsProvider("local")
        val registry = VfsProviderRegistry(local)
        val remote = FakeVfsProvider("srv-1")

        registry.register(remote)
        assertSame(remote, registry.findProvider("srv-1"))
        assertSame(remote, registry.getProvider("srv-1"))
        assertTrue(registry.isServerConnected("srv-1"))
        assertEquals(setOf("srv-1"), registry.connectedServerIds.value)

        registry.unregister("srv-1")
        assertNull(registry.findProvider("srv-1"))
        assertFalse(registry.isServerConnected("srv-1"))
        assertTrue(registry.connectedServerIds.value.isEmpty())
    }

    @Test
    fun localProviderCannotBeUnregisteredOrDisconnected() = runTest {
        val local = FakeVfsProvider("local")
        val registry = VfsProviderRegistry(local)

        assertFalse(registry.isServerConnected("local"))
        assertTrue(registry.connectedServerIds.value.isEmpty())

        registry.unregister("local")
        registry.disconnectServer("local")

        assertSame(local, registry.getProvider("local"))
        assertEquals(0, local.disconnectCount)
    }

    @Test(expected = IllegalStateException::class)
    fun getProviderThrowsWhenNotRegistered() {
        val registry = VfsProviderRegistry(FakeVfsProvider("local"))
        registry.getProvider("tidak-terdaftar")
    }

    @Test
    fun connectServerSuccessRegistersProviderAndUpdatesConnectedIds() = runTest {
        val registry = VfsProviderRegistry(FakeVfsProvider("local"))
        val config = sampleConfig("srv-ok")
        val created = FakeVfsProvider("srv-ok")

        val result = registry.connectServer(config, secret = "uji-secret") { _, _ -> created }

        assertTrue(result.isSuccess)
        assertSame(created, result.getOrNull())
        assertEquals(1, created.connectCount)
        assertTrue(registry.isServerConnected("srv-ok"))
        assertEquals(setOf("srv-ok"), registry.connectedServerIds.value)
        assertSame(created, registry.getProvider("srv-ok"))
    }

    @Test
    fun connectServerFailureDoesNotRegisterAndSanitizesSecret() = runTest {
        val registry = VfsProviderRegistry(FakeVfsProvider("local"))
        val config = sampleConfig("srv-fail")
        val secret = "secret-tidak-boleh-bocor"
        val failing = FakeVfsProvider(
            providerId = "srv-fail",
            connectResult = Result.failure(IOException("Auth gagal dengan kredensial $secret"))
        )

        val result = registry.connectServer(config, secret = secret) { _, _ -> failing }

        assertTrue(result.isFailure)
        assertEquals(1, failing.connectCount)
        assertEquals(1, failing.disconnectCount)
        assertNull(registry.findProvider("srv-fail"))
        assertFalse(registry.isServerConnected("srv-fail"))
        assertTrue(registry.connectedServerIds.value.isEmpty())
        val message = result.exceptionOrNull()?.message.orEmpty()
        assertFalse(message.contains(secret))
    }

    @Test
    fun reconnectSameServerDisconnectsPreviousProviderFirst() = runTest {
        val registry = VfsProviderRegistry(FakeVfsProvider("local"))
        val config = sampleConfig("srv-re")
        val first = FakeVfsProvider("srv-re")
        val second = FakeVfsProvider("srv-re")

        assertTrue(registry.connectServer(config, null) { _, _ -> first }.isSuccess)
        assertTrue(registry.connectServer(config, null) { _, _ -> second }.isSuccess)

        assertEquals(1, first.disconnectCount)
        assertEquals(1, second.connectCount)
        assertSame(second, registry.getProvider("srv-re"))
        assertEquals(setOf("srv-re"), registry.connectedServerIds.value)
    }

    @Test
    fun disconnectServerSwallowsExceptionAndUnregisters() = runTest {
        val registry = VfsProviderRegistry(FakeVfsProvider("local"))
        val remote = FakeVfsProvider("srv-err-disc", disconnectThrows = true)
        registry.register(remote)

        registry.disconnectServer("srv-err-disc")

        assertEquals(1, remote.disconnectCount)
        assertNull(registry.findProvider("srv-err-disc"))
        assertTrue(registry.connectedServerIds.value.isEmpty())
    }

    @Test
    fun disconnectAllDisconnectsAllServersAndKeepsLocal() = runTest {
        val local = FakeVfsProvider("local")
        val registry = VfsProviderRegistry(local)
        val p1 = FakeVfsProvider("srv-1")
        val p2 = FakeVfsProvider("srv-2")
        registry.register(p1)
        registry.register(p2)

        registry.disconnectAll()

        assertEquals(1, p1.disconnectCount)
        assertEquals(1, p2.disconnectCount)
        assertEquals(0, local.disconnectCount)
        assertTrue(registry.connectedServerIds.value.isEmpty())
        assertSame(local, registry.getProvider("local"))
    }

    @Test
    fun registerReplacingSameIdReturnsPreviousProvider() {
        val registry = VfsProviderRegistry(FakeVfsProvider("local"))
        val first = FakeVfsProvider("srv-dup")
        val second = FakeVfsProvider("srv-dup")

        assertNull(registry.register(first))
        assertNull(registry.register(first))
        assertSame(first, registry.register(second))
        assertSame(second, registry.getProvider("srv-dup"))
        assertEquals(setOf("srv-dup"), registry.connectedServerIds.value)
    }

    @Test
    fun concurrentConnectServerForSameIdSerializesAndLeavesNoOrphan() = runTest {
        val registry = VfsProviderRegistry(FakeVfsProvider("local"))
        val config = sampleConfig("srv-race")
        val created = mutableListOf<FakeVfsProvider>()
        val factory = VfsProviderFactory { cfg, _ ->
            FakeVfsProvider(providerId = cfg.id, connectDelayMs = 50L).also { created.add(it) }
        }

        val first = async { registry.connectServer(config, secret = null, factory = factory) }
        val second = async { registry.connectServer(config, secret = null, factory = factory) }

        assertTrue(first.await().isSuccess)
        assertTrue(second.await().isSuccess)
        assertEquals(2, created.size)

        val registered = registry.getProvider("srv-race")
        val others = created.filter { it !== registered }
        assertEquals(1, others.size)
        assertEquals(1, others.single().disconnectCount)
        assertFalse(others.single().isConnected())
        assertEquals(setOf("srv-race"), registry.connectedServerIds.value)
        assertEquals(1, created.count { it.isConnected() })
    }

    private fun sampleConfig(id: String): ServerConfig = ServerConfig(
        id = id,
        label = "Test Server",
        protocol = ProtocolType.SMB,
        host = "192.168.1.50",
        port = 445,
        shareName = "Share"
    )

    private class FakeVfsProvider(
        override val providerId: String,
        private val connectResult: Result<Unit> = Result.success(Unit),
        private val disconnectThrows: Boolean = false,
        private val connectDelayMs: Long = 0L
    ) : VfsProvider {
        var connectCount = 0
            private set
        var disconnectCount = 0
            private set
        private var connected = false

        override suspend fun connect(): Result<Unit> {
            connectCount++
            if (connectDelayMs > 0L) {
                delay(connectDelayMs)
            }
            if (connectResult.isSuccess) {
                connected = true
            }
            return connectResult
        }

        override suspend fun disconnect() {
            disconnectCount++
            connected = false
            if (disconnectThrows) {
                throw IOException("Disconnect error")
            }
        }

        override suspend fun isConnected(): Boolean = connected
        override suspend fun listFiles(path: String): Result<List<VfsFile>> = Result.success(emptyList())
        override suspend fun openInputStream(path: String): InputStream = ByteArrayInputStream(ByteArray(0))
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream = ByteArrayOutputStream()
        override suspend fun createDirectory(path: String): Result<Unit> = Result.success(Unit)
        override suspend fun delete(path: String, recursive: Boolean): Result<Unit> = Result.success(Unit)
        override suspend fun rename(oldPath: String, newPath: String): Result<Unit> = Result.success(Unit)
        override suspend fun exists(path: String): Boolean = false
    }
}
