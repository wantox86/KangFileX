package com.wantox86.kangfilex.domain.vfs

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.VfsFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class ServerConnectionTesterTest {

    private val smbConfig = ServerConfig(
        id = "srv-smb-1",
        label = "NAS Kantor",
        protocol = ProtocolType.SMB,
        host = "192.168.1.5",
        port = 445,
        rootPath = "/ignored-for-smb",
        username = "budi",
        shareName = "Share"
    )

    private val ftpConfig = ServerConfig(
        id = "srv-ftp-1",
        label = "FTP Server",
        protocol = ProtocolType.FTP,
        host = "ftp.example.com",
        port = 21,
        rootPath = "/pub",
        username = "user1"
    )

    private class FakeVfsProvider(
        override val providerId: String,
        private val onConnect: suspend () -> Result<Unit> = { Result.success(Unit) },
        private val onListFiles: suspend (String) -> Result<List<VfsFile>> = { Result.success(emptyList()) }
    ) : VfsProvider {
        val listFilesCalls = mutableListOf<String>()
        var disconnectCount: Int = 0
        private var connected: Boolean = false

        override suspend fun connect(): Result<Unit> {
            val result = onConnect()
            if (result.isSuccess) {
                connected = true
            }
            return result
        }

        override suspend fun disconnect() {
            connected = false
            disconnectCount++
        }

        override suspend fun isConnected(): Boolean = connected

        override suspend fun listFiles(path: String): Result<List<VfsFile>> {
            listFilesCalls.add(path)
            return onListFiles(path)
        }

        override suspend fun openInputStream(path: String): InputStream =
            ByteArrayInputStream(ByteArray(0))

        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream =
            ByteArrayOutputStream()

        override suspend fun createDirectory(path: String): Result<Unit> = Result.success(Unit)
        override suspend fun delete(path: String, recursive: Boolean): Result<Unit> = Result.success(Unit)
        override suspend fun rename(oldPath: String, newPath: String): Result<Unit> = Result.success(Unit)
        override suspend fun exists(path: String): Boolean = false
    }

    @Test
    fun testSuccessConnectsListsRootDisconnectsOnceWithUniqueTempIdAndUntouchedRegistry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val registry = VfsProviderRegistry(FakeVfsProvider("local"))
        var createdProvider: FakeVfsProvider? = null
        var createdConfigId: String? = null

        val factory = VfsProviderFactory { cfg, _ ->
            createdConfigId = cfg.id
            FakeVfsProvider(providerId = cfg.id).also { createdProvider = it }
        }

        val tester = ServerConnectionTester(factory = factory, ioDispatcher = dispatcher)
        val result = tester.test(smbConfig, "pw-ok")

        assertEquals(ServerTestResult.Success, result)
        assertEquals(1, createdProvider?.disconnectCount)
        assertEquals(listOf("/"), createdProvider?.listFilesCalls)
        assertNotEquals(smbConfig.id, createdConfigId)
        assertTrue(createdConfigId?.startsWith("test-") == true)
        assertTrue(registry.connectedServerIds.value.isEmpty())
        assertNull(registry.findProvider(smbConfig.id))
        assertNull(createdConfigId?.let { registry.findProvider(it) })
    }

    @Test
    fun testFtpUsesConfiguredRootPathForListFiles() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var createdProvider: FakeVfsProvider? = null

        val factory = VfsProviderFactory { cfg, _ ->
            FakeVfsProvider(providerId = cfg.id).also { createdProvider = it }
        }

        val tester = ServerConnectionTester(factory = factory, ioDispatcher = dispatcher)
        val result = tester.test(ftpConfig, "pw-ftp")

        assertEquals(ServerTestResult.Success, result)
        assertEquals(listOf("/pub"), createdProvider?.listFilesCalls)
        assertEquals(1, createdProvider?.disconnectCount)
    }

    @Test
    fun testConnectFailureWithVfsConnectionExceptionReturnsAuthFailedAndDisconnects() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var createdProvider: FakeVfsProvider? = null

        val factory = VfsProviderFactory { cfg, _ ->
            FakeVfsProvider(
                providerId = cfg.id,
                onConnect = {
                    Result.failure(VfsConnectionException(ConnectionErrorKind.AUTH_FAILED))
                }
            ).also { createdProvider = it }
        }

        val tester = ServerConnectionTester(factory = factory, ioDispatcher = dispatcher)
        val result = tester.test(smbConfig, "pw-salah")

        assertTrue(result is ServerTestResult.Failure)
        val failure = result as ServerTestResult.Failure
        assertEquals(ConnectionErrorKind.AUTH_FAILED, failure.kind)
        assertEquals(
            VfsConnectionException.defaultMessage(ConnectionErrorKind.AUTH_FAILED),
            failure.message
        )
        assertEquals(1, createdProvider?.disconnectCount)
    }

    @Test
    fun testConnectFailureWithGenericExceptionContainingSecretReturnsUnknownAndMasksSecret() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val testSecret = "pw-uji-rahasia"
        var createdProvider: FakeVfsProvider? = null

        val factory = VfsProviderFactory { cfg, _ ->
            FakeVfsProvider(
                providerId = cfg.id,
                onConnect = {
                    Result.failure(IOException("Auth gagal untuk secret $testSecret di host"))
                }
            ).also { createdProvider = it }
        }

        val tester = ServerConnectionTester(factory = factory, ioDispatcher = dispatcher)
        val result = tester.test(smbConfig, testSecret)

        assertTrue(result is ServerTestResult.Failure)
        val failure = result as ServerTestResult.Failure
        assertEquals(ConnectionErrorKind.UNKNOWN, failure.kind)
        assertFalse(failure.message.contains(testSecret))
        assertEquals(1, createdProvider?.disconnectCount)
    }

    @Test
    fun testConnectFailureWithVfsConnectionExceptionContainingSecretMasksSecret() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val testSecret = "pw-uji-rahasia"
        var createdProvider: FakeVfsProvider? = null

        val factory = VfsProviderFactory { cfg, _ ->
            FakeVfsProvider(
                providerId = cfg.id,
                onConnect = {
                    Result.failure(
                        VfsConnectionException(
                            ConnectionErrorKind.AUTH_FAILED,
                            "Login ditolak untuk $testSecret"
                        )
                    )
                }
            ).also { createdProvider = it }
        }

        val tester = ServerConnectionTester(factory = factory, ioDispatcher = dispatcher)
        val result = tester.test(smbConfig, testSecret)

        assertTrue(result is ServerTestResult.Failure)
        val failure = result as ServerTestResult.Failure
        assertEquals(ConnectionErrorKind.AUTH_FAILED, failure.kind)
        assertFalse(failure.message.contains(testSecret))
        assertEquals(1, createdProvider?.disconnectCount)
    }

    @Test
    fun testListFilesGenericFailureReturnsUnknownAndDisconnects() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var createdProvider: FakeVfsProvider? = null

        val factory = VfsProviderFactory { cfg, _ ->
            FakeVfsProvider(
                providerId = cfg.id,
                onListFiles = { Result.failure(IOException("I/O error")) }
            ).also { createdProvider = it }
        }

        val tester = ServerConnectionTester(factory = factory, ioDispatcher = dispatcher)
        val result = tester.test(smbConfig, "pw-ok")

        assertTrue(result is ServerTestResult.Failure)
        val failure = result as ServerTestResult.Failure
        assertEquals(ConnectionErrorKind.UNKNOWN, failure.kind)
        assertEquals("Terhubung, tetapi gagal membaca folder root", failure.message)
        assertEquals(1, createdProvider?.disconnectCount)
    }

    @Test
    fun testListFilesNotFoundFailureReturnsShareNotFoundAndDisconnects() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var createdProvider: FakeVfsProvider? = null

        val factory = VfsProviderFactory { cfg, _ ->
            FakeVfsProvider(
                providerId = cfg.id,
                onListFiles = { Result.failure(FileNotFoundException("Directory not found")) }
            ).also { createdProvider = it }
        }

        val tester = ServerConnectionTester(factory = factory, ioDispatcher = dispatcher)
        val result = tester.test(ftpConfig, "pw-ok")

        assertTrue(result is ServerTestResult.Failure)
        val failure = result as ServerTestResult.Failure
        assertEquals(ConnectionErrorKind.SHARE_NOT_FOUND, failure.kind)
        assertEquals("Folder root tidak ditemukan", failure.message)
        assertEquals(1, createdProvider?.disconnectCount)
    }

    @Test
    fun testListFilesVfsConnectionExceptionPreservesKindMessageAndMasksSecret() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val testSecret = "rahasia-uji-522"
        var createdProvider: FakeVfsProvider? = null
        val specificMessage =
            "Server menolak daftar folder (522): server mensyaratkan reuse sesi TLS (belum didukung)"

        val factory = VfsProviderFactory { cfg, _ ->
            FakeVfsProvider(
                providerId = cfg.id,
                onListFiles = {
                    Result.failure(
                        VfsConnectionException(ConnectionErrorKind.TLS_ERROR, specificMessage)
                    )
                }
            ).also { createdProvider = it }
        }

        val tester = ServerConnectionTester(factory = factory, ioDispatcher = dispatcher)
        val result = tester.test(ftpConfig, testSecret)

        assertTrue(result is ServerTestResult.Failure)
        val failure = result as ServerTestResult.Failure
        assertEquals(ConnectionErrorKind.TLS_ERROR, failure.kind)
        assertEquals(specificMessage, failure.message)
        assertNotEquals("Terhubung, tetapi gagal membaca folder root", failure.message)
        assertEquals(1, createdProvider?.disconnectCount)

        // Pastikan secret yang kebetulan muncul di pesan error listFiles disamarkan menjadi "***"
        var secretProvider: FakeVfsProvider? = null
        val factoryWithSecret = VfsProviderFactory { cfg, _ ->
            FakeVfsProvider(
                providerId = cfg.id,
                onListFiles = {
                    Result.failure(
                        VfsConnectionException(
                            ConnectionErrorKind.TLS_ERROR,
                            "Server menolak daftar folder (522): token $testSecret ditolak"
                        )
                    )
                }
            ).also { secretProvider = it }
        }

        val secretTester = ServerConnectionTester(factory = factoryWithSecret, ioDispatcher = dispatcher)
        val secretResult = secretTester.test(ftpConfig, testSecret)

        assertTrue(secretResult is ServerTestResult.Failure)
        val secretFailure = secretResult as ServerTestResult.Failure
        assertEquals(ConnectionErrorKind.TLS_ERROR, secretFailure.kind)
        assertFalse(secretFailure.message.contains(testSecret))
        assertTrue(secretFailure.message.contains("***"))
        assertEquals(1, secretProvider?.disconnectCount)
    }

    @Test
    fun testTimeoutReturnsTimeoutFailureAndDisconnects() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var createdProvider: FakeVfsProvider? = null

        val factory = VfsProviderFactory { cfg, _ ->
            FakeVfsProvider(
                providerId = cfg.id,
                onConnect = {
                    delay(Long.MAX_VALUE)
                    Result.success(Unit)
                }
            ).also { createdProvider = it }
        }

        val tester = ServerConnectionTester(
            factory = factory,
            ioDispatcher = dispatcher,
            timeoutMillis = 1_000L
        )
        val result = tester.test(smbConfig, "pw-ok")

        assertTrue(result is ServerTestResult.Failure)
        val failure = result as ServerTestResult.Failure
        assertEquals(ConnectionErrorKind.TIMEOUT, failure.kind)
        assertEquals(
            VfsConnectionException.defaultMessage(ConnectionErrorKind.TIMEOUT),
            failure.message
        )
        assertEquals(1, createdProvider?.disconnectCount)
    }

    @Test
    fun testValidationConfigInvalidDoesNotInvokeFactory() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var factoryCalls = 0
        val factory = VfsProviderFactory { cfg, _ ->
            factoryCalls++
            FakeVfsProvider(cfg.id)
        }
        val tester = ServerConnectionTester(factory = factory, ioDispatcher = dispatcher)

        val emptyHostResult = tester.test(smbConfig.copy(host = "   "), null)
        assertTrue(emptyHostResult is ServerTestResult.Failure)
        assertEquals(
            ConnectionErrorKind.CONFIG_INVALID,
            (emptyHostResult as ServerTestResult.Failure).kind
        )
        assertEquals("Host belum diisi", emptyHostResult.message)

        val emptyShareResult = tester.test(smbConfig.copy(shareName = " "), null)
        assertTrue(emptyShareResult is ServerTestResult.Failure)
        assertEquals(
            ConnectionErrorKind.CONFIG_INVALID,
            (emptyShareResult as ServerTestResult.Failure).kind
        )
        assertEquals("Nama share belum diisi", emptyShareResult.message)

        val invalidFtpPortResult = tester.test(ftpConfig.copy(port = 70000), null)
        assertTrue(invalidFtpPortResult is ServerTestResult.Failure)
        assertEquals(
            ConnectionErrorKind.CONFIG_INVALID,
            (invalidFtpPortResult as ServerTestResult.Failure).kind
        )

        assertEquals(0, factoryCalls)
    }

    @Test
    fun testCancellationExceptionIsNotSwallowedAndStillDisconnects() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var createdProvider: FakeVfsProvider? = null

        val factory = VfsProviderFactory { cfg, _ ->
            FakeVfsProvider(
                providerId = cfg.id,
                onConnect = { throw CancellationException("dibatalkan") }
            ).also { createdProvider = it }
        }

        val tester = ServerConnectionTester(factory = factory, ioDispatcher = dispatcher)
        try {
            tester.test(smbConfig, "pw-ok")
            fail("Seharusnya melempar CancellationException")
        } catch (_: CancellationException) {
            // Diharapkan
        }
        assertEquals(1, createdProvider?.disconnectCount)
    }
}
