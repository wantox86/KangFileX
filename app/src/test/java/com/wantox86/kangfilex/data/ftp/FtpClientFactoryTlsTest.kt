package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import org.apache.commons.net.ftp.FTPSClient
import org.apache.commons.net.util.TrustManagerUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

class FtpClientFactoryTlsTest {

    private fun configFor(
        protocol: ProtocolType,
        host: String = "ftp.contoh.local",
        port: Int = protocol.defaultPort,
        passiveMode: Boolean = true
    ): ServerConfig = ServerConfig(
        id = "srv-tls-1",
        label = "Uji TLS FTP",
        protocol = protocol,
        host = host,
        port = port,
        passiveMode = passiveMode
    )

    @Test
    fun ftpesAndFtpsUseNonDefaultValidityOnlyTrustManager() {
        val validityOnlyTm = TrustManagerUtils.getValidateServerCertificateTrustManager()
        val acceptAllTm = TrustManagerUtils.getAcceptAllTrustManager()

        for (protocol in listOf(ProtocolType.FTPES, ProtocolType.FTPS)) {
            val client = FtpClientFactory.create(configFor(protocol))
            assertTrue("Protokol $protocol harus menghasilkan FTPSClient", client is FTPSClient)
            val ftpsClient = client as FTPSClient
            val trustManager = ftpsClient.trustManager
            assertNotNull("TrustManager tidak boleh null untuk $protocol", trustManager)
            assertNotSame(
                "TrustManager untuk $protocol tidak boleh default validity-only",
                validityOnlyTm,
                trustManager
            )
            assertNotSame(
                "TrustManager untuk $protocol tidak boleh accept-all",
                acceptAllTm,
                trustManager
            )
            assertTrue("TrustManager harus bertipe X509TrustManager", trustManager is X509TrustManager)
            assertTrue(
                "Trust store platform harus memiliki daftar CA penerbit",
                (trustManager as X509TrustManager).acceptedIssuers.isNotEmpty()
            )
            assertTrue(
                "Endpoint checking harus aktif untuk $protocol",
                ftpsClient.isEndpointCheckingEnabled
            )
        }

        val plainClient = FtpClientFactory.create(configFor(ProtocolType.FTP))
        assertFalse("Protokol FTP biasa tidak boleh menghasilkan FTPSClient", plainClient is FTPSClient)
    }

    @Test
    fun ftpesAndFtpsBindExpectedHostInAceFormForUnicodeAndKeepAsciiUnchanged() {
        for (protocol in listOf(ProtocolType.FTPES, ProtocolType.FTPS)) {
            val unicodeClient = FtpClientFactory.create(
                configFor(protocol, host = "  büro.example  ")
            ) as FTPSClient
            val unicodeTm = unicodeClient.trustManager as HostBoundTrustManager
            assertEquals("xn--bro-hoa.example", unicodeTm.expectedHost)

            val asciiClient = FtpClientFactory.create(
                configFor(protocol, host = "  FTP.Example.Test  ")
            ) as FTPSClient
            val asciiTm = asciiClient.trustManager as HostBoundTrustManager
            assertEquals("FTP.Example.Test", asciiTm.expectedHost)
        }
    }

    @Test
    fun factoryCreateRejectsInvalidHostWithIllegalArgumentException() {
        var thrown: IllegalArgumentException? = null
        try {
            FtpClientFactory.create(configFor(ProtocolType.FTPS, host = "user@büro.example"))
        } catch (e: IllegalArgumentException) {
            thrown = e
        }
        assertNotNull("Host tidak valid seharusnya melempar IllegalArgumentException", thrown)
    }

    @Test(timeout = 30000)
    fun implicitFtpsToSelfSignedServerIsRejected() {
        withSelfSignedTlsServer { serverPort ->
            val client = FtpClientFactory.create(
                configFor(ProtocolType.FTPS, host = "localhost", port = serverPort)
            )
            client.connectTimeout = 5000
            client.defaultTimeout = 5000
            try {
                var thrown: Throwable? = null
                try {
                    client.connect("localhost", serverPort)
                } catch (e: Throwable) {
                    thrown = e
                }
                if (thrown == null) {
                    fail("Sertifikat self-signed seharusnya ditolak")
                }
                val causes = collectCauses(thrown!!)
                assertTrue(
                    "Diharapkan SSLException pada rantai cause, tetapi mendapat: ${thrown.javaClass.name}",
                    causes.any { it is SSLException }
                )
            } finally {
                runCatching { client.disconnect() }
            }
        }
    }

    @Test(timeout = 30000)
    fun connectorOpenToSelfSignedFtpsServerThrowsTlsError() {
        withSelfSignedTlsServer { serverPort ->
            val config = configFor(ProtocolType.FTPS, host = "localhost", port = serverPort)
            var thrown: VfsConnectionException? = null
            try {
                CommonsNetFtpConnector().open(config, null)
            } catch (e: VfsConnectionException) {
                thrown = e
            }
            assertNotNull(
                "Koneksi ke server FTPS self-signed seharusnya melempar VfsConnectionException",
                thrown
            )
            assertEquals(ConnectionErrorKind.TLS_ERROR, thrown!!.kind)
            val message = thrown.message.orEmpty()
            assertEquals(VfsConnectionException.defaultMessage(ConnectionErrorKind.TLS_ERROR), message)
            assertTrue("Pesan error TLS tidak boleh kosong", message.isNotBlank())
            assertFalse("Pesan error tidak boleh memuat password", message.contains(TEST_STORE_PASSWORD))
        }
    }

    /**
     * Membuat keystore self-signed sementara dengan `keytool` dan menjalankan server TLS lokal
     * pada port acak di 127.0.0.1 untuk menguji penolakan sertifikat self-signed.
     */
    private fun withSelfSignedTlsServer(block: (port: Int) -> Unit) {
        val javaHome = System.getProperty("java.home").orEmpty()
        val keytoolFile = File(javaHome, "bin/keytool")
        Assume.assumeTrue("keytool tidak ditemukan di $keytoolFile", keytoolFile.isFile)

        val tempDir = Files.createTempDirectory("ftps-tls-test-")
        try {
            val keystorePath = tempDir.resolve("ks.p12")
            val process = ProcessBuilder(
                keytoolFile.absolutePath,
                "-genkeypair",
                "-alias", "t",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "2",
                "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost,ip:127.0.0.1",
                "-keystore", keystorePath.toAbsolutePath().toString(),
                "-storetype", "PKCS12",
                "-storepass", TEST_STORE_PASSWORD,
                "-keypass", TEST_STORE_PASSWORD
            )
                .redirectErrorStream(true)
                .start()
            process.inputStream.use { it.readBytes() }
            val exitCode = process.waitFor()
            Assume.assumeTrue("keytool gagal membuat keystore uji (exit=$exitCode)", exitCode == 0)

            val storePasswordChars = TEST_STORE_PASSWORD.toCharArray()
            val keyStore = KeyStore.getInstance("PKCS12")
            Files.newInputStream(keystorePath).use { input ->
                keyStore.load(input, storePasswordChars)
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(keyStore, storePasswordChars)
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(kmf.keyManagers, null, null)

            val serverSocket = sslContext.serverSocketFactory.createServerSocket(
                0,
                1,
                InetAddress.getByName("127.0.0.1")
            ) as SSLServerSocket

            try {
                Thread {
                    try {
                        serverSocket.accept().use { accepted ->
                            try {
                                (accepted as SSLSocket).startHandshake()
                            } catch (_: Throwable) {
                                // Handshake diharapkan gagal saat klien menolak sertifikat self-signed.
                            }
                        }
                    } catch (_: Throwable) {
                        // Server socket ditutup saat pembersihan.
                    }
                }.apply {
                    isDaemon = true
                    name = "ftps-self-signed-test-server"
                    start()
                }

                block(serverSocket.localPort)
            } finally {
                runCatching { serverSocket.close() }
            }
        } finally {
            runCatching { tempDir.toFile().deleteRecursively() }
        }
    }

    private fun collectCauses(root: Throwable): List<Throwable> {
        val result = ArrayList<Throwable>(4)
        var current: Throwable? = root
        var depth = 0
        while (current != null && depth < 16 && !result.contains(current)) {
            result.add(current)
            current = current.cause
            depth++
        }
        return result
    }

    private companion object {
        const val TEST_STORE_PASSWORD = "changeit"
    }
}
