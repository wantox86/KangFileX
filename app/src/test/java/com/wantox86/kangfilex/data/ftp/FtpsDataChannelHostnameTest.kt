package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import org.apache.commons.net.ftp.FTPSClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume
import org.junit.Test
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class FtpsDataChannelHostnameTest {

    private fun configFor(
        protocol: ProtocolType,
        host: String = "localhost",
        port: Int = protocol.defaultPort,
        passiveMode: Boolean = true
    ): ServerConfig = ServerConfig(
        id = "srv-ftps-data-1",
        label = "Uji Hostname Kanal Data FTPS",
        protocol = protocol,
        host = host,
        port = port,
        passiveMode = passiveMode
    )

    @Test(timeout = 30000)
    fun factoryWrapsTrustManagerWithTrimmedExpectedHostForFtpesAndFtps() {
        for (protocol in listOf(ProtocolType.FTPES, ProtocolType.FTPS)) {
            val client = FtpClientFactory.create(
                configFor(protocol, host = "  ftp.contoh.local ")
            )
            assertTrue("Protokol $protocol harus menghasilkan FTPSClient", client is FTPSClient)
            val ftpsClient = client as FTPSClient
            val tm = ftpsClient.trustManager
            assertTrue(
                "TrustManager untuk $protocol harus bertipe HostBoundTrustManager",
                tm is HostBoundTrustManager
            )
            assertEquals(
                "ftp.contoh.local",
                (tm as HostBoundTrustManager).expectedHost
            )
            assertTrue(
                "Endpoint checking kanal kontrol harus tetap aktif untuk $protocol",
                ftpsClient.isEndpointCheckingEnabled
            )
        }
    }

    @Test(timeout = 30000)
    fun dataChannelCertificateHostnameMismatchIsRejected() {
        withTempDir { tempDir ->
            val controlIdentity = generateIdentity(
                tempDir = tempDir,
                fileName = "control.p12",
                dname = "CN=localhost",
                san = "dns:localhost,ip:127.0.0.1"
            )
            val dataMismatchIdentity = generateIdentity(
                tempDir = tempDir,
                fileName = "data-mismatch.p12",
                dname = "CN=evil.example.test",
                san = "dns:evil.example.test"
            )
            // Kedua sertifikat dipercaya oleh baseTrustManager uji (rantai valid);
            // yang diuji murni verifikasi hostname kanal data oleh HostBoundTrustManager.
            val testTm = trustManagerFor(controlIdentity.cert, dataMismatchIdentity.cert)

            FakeImplicitFtpsServer(
                controlSslContext = controlIdentity.sslContext,
                dataSslContext = dataMismatchIdentity.sslContext
            ).use { server ->
                val client = FtpClientFactory.create(
                    config = configFor(ProtocolType.FTPS, host = "localhost", port = server.port),
                    baseTrustManager = testTm
                ) as FTPSClient
                client.connectTimeout = 5000
                client.defaultTimeout = 5000
                client.setDataTimeout(Duration.ofSeconds(5))
                try {
                    client.connect("localhost", server.port)
                    client.soTimeout = 5000
                    client.enterLocalPassiveMode() // connect() mereset ke mode aktif; produksi juga mengulang ini setelah connect
                    assertTrue("Login kontrol harus berhasil", client.login("u", "p"))
                    client.execPBSZ(0L)
                    client.execPROT("P")

                    var names: Array<String>? = null
                    var thrown: Throwable? = null
                    try {
                        names = client.listNames()
                    } catch (e: Throwable) {
                        thrown = e
                    }

                    assertNotNull(
                        "Kanal data dengan sertifikat hostname tidak cocok seharusnya ditolak",
                        thrown
                    )
                    assertFalse(
                        "Hasil listing kanal data tidak boleh mengembalikan file1.txt",
                        names?.contains("file1.txt") == true
                    )
                    val causes = collectCauses(thrown!!)
                    assertTrue(
                        "Diharapkan HostnameMismatchException pada rantai cause, " +
                            "tetapi mendapat: ${causes.map { "${it.javaClass.name}: ${it.message}" }}",
                        causes.any { it is HostnameMismatchException }
                    )
                    val mismatch = causes.first { it is HostnameMismatchException }
                    assertTrue(
                        "Pesan HostnameMismatchException harus memuat \"tidak cocok dengan host 'localhost'\", " +
                            "tetapi mendapat: ${mismatch.message}",
                        mismatch.message?.contains("tidak cocok dengan host 'localhost'") == true
                    )
                } finally {
                    runCatching { client.disconnect() }
                }
            }
        }
    }

    @Test(timeout = 30000)
    fun controlChannelHostnameMismatchRejectedWithExtendedPlatformDelegate() {
        withTempDir { tempDir ->
            val controlIdentity = generateIdentity(
                tempDir = tempDir,
                fileName = "control-mismatch.p12",
                dname = "CN=evil.example.test",
                san = "dns:evil.example.test"
            )
            // Sertifikat dipercaya oleh baseTrustManager uji (rantai valid);
            // delegate platform extended menolak lebih dulu lewat endpoint identification JDK.
            val testTm = trustManagerFor(controlIdentity.cert)

            FakeImplicitFtpsServer(
                controlSslContext = controlIdentity.sslContext,
                dataSslContext = controlIdentity.sslContext
            ).use { server ->
                val client = FtpClientFactory.create(
                    config = configFor(ProtocolType.FTPS, host = "localhost", port = server.port),
                    baseTrustManager = testTm
                ) as FTPSClient
                client.connectTimeout = 5000
                client.defaultTimeout = 5000
                try {
                    var thrown: Throwable? = null
                    var loggedIn = false
                    try {
                        client.connect("localhost", server.port)
                        loggedIn = client.login("u", "p")
                    } catch (e: Throwable) {
                        thrown = e
                    }
                    assertFalse(
                        "Login tidak boleh berhasil saat hostname sertifikat kanal kontrol tidak cocok",
                        loggedIn
                    )
                    if (thrown == null) {
                        fail("Kanal kontrol dengan sertifikat hostname tidak cocok seharusnya ditolak")
                    }
                    val causes = collectCauses(thrown!!)
                    assertTrue(
                        "Diharapkan SSLException pada rantai cause, " +
                            "tetapi mendapat: ${causes.map { "${it.javaClass.name}: ${it.message}" }}",
                        causes.any { it is SSLException }
                    )
                    assertTrue(
                        "Diharapkan CertificateException pada rantai cause, " +
                            "tetapi mendapat: ${causes.map { "${it.javaClass.name}: ${it.message}" }}",
                        causes.any { it is CertificateException }
                    )
                } finally {
                    runCatching { client.disconnect() }
                }
            }
        }
    }

    @Test(timeout = 30000)
    fun controlChannelHostnameMismatchRejectedByHostBoundTrustManagerWithPlainDelegate() {
        withTempDir { tempDir ->
            val controlIdentity = generateIdentity(
                tempDir = tempDir,
                fileName = "control-mismatch-plain.p12",
                dname = "CN=evil.example.test",
                san = "dns:evil.example.test"
            )
            // Delegate non-extended memastikan verifikasi hostname kanal kontrol dijalankan
            // langsung oleh HostBoundTrustManager.
            val testTm = plainTrustManagerFor(controlIdentity.cert)

            FakeImplicitFtpsServer(
                controlSslContext = controlIdentity.sslContext,
                dataSslContext = controlIdentity.sslContext
            ).use { server ->
                val client = FtpClientFactory.create(
                    config = configFor(ProtocolType.FTPS, host = "localhost", port = server.port),
                    baseTrustManager = testTm
                ) as FTPSClient
                client.connectTimeout = 5000
                client.defaultTimeout = 5000
                try {
                    var thrown: Throwable? = null
                    try {
                        client.connect("localhost", server.port)
                    } catch (e: Throwable) {
                        thrown = e
                    }
                    if (thrown == null) {
                        fail("Kanal kontrol dengan sertifikat hostname tidak cocok seharusnya ditolak")
                    }
                    val causes = collectCauses(thrown!!)
                    assertTrue(
                        "Diharapkan HostnameMismatchException pada rantai cause, " +
                            "tetapi mendapat: ${causes.map { "${it.javaClass.name}: ${it.message}" }}",
                        causes.any { it is HostnameMismatchException }
                    )
                    val mismatch = causes.first { it is HostnameMismatchException }
                    assertTrue(
                        "Pesan HostnameMismatchException harus memuat \"tidak cocok dengan host 'localhost'\", " +
                            "tetapi mendapat: ${mismatch.message}",
                        mismatch.message?.contains("tidak cocok dengan host 'localhost'") == true
                    )
                    assertTrue(
                        "Diharapkan SSLException pada rantai cause, " +
                            "tetapi mendapat: ${causes.map { "${it.javaClass.name}: ${it.message}" }}",
                        causes.any { it is SSLException }
                    )
                } finally {
                    runCatching { client.disconnect() }
                }
            }
        }
    }

    @Test(timeout = 30000)
    fun connectorHostnameMismatchMapsToSpecificTlsMessage() {
        withTempDir { tempDir ->
            val controlIdentity = generateIdentity(
                tempDir = tempDir,
                fileName = "control-mismatch-connector.p12",
                dname = "CN=evil.example.test",
                san = "dns:evil.example.test"
            )
            val testTm = plainTrustManagerFor(controlIdentity.cert)

            FakeImplicitFtpsServer(
                controlSslContext = controlIdentity.sslContext,
                dataSslContext = controlIdentity.sslContext
            ).use { server ->
                val connector = CommonsNetFtpConnector(testTm)
                var thrown: VfsConnectionException? = null
                try {
                    connector.open(
                        configFor(ProtocolType.FTPS, host = "localhost", port = server.port),
                        null
                    ).close()
                } catch (e: VfsConnectionException) {
                    thrown = e
                }
                assertNotNull(
                    "Koneksi FTPS dengan hostname sertifikat tidak cocok seharusnya melempar VfsConnectionException",
                    thrown
                )
                assertEquals(ConnectionErrorKind.TLS_ERROR, thrown!!.kind)
                val message = thrown.message.orEmpty()
                assertEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, message)
                assertFalse(
                    "Pesan error tidak boleh memuat password keystore uji",
                    message.contains(TEST_STORE_PASSWORD)
                )
                val causeMessage = thrown.cause?.message.orEmpty()
                assertFalse(
                    "Pesan cause tidak boleh memuat password keystore uji",
                    causeMessage.contains(TEST_STORE_PASSWORD)
                )
            }
        }
    }

    @Test(timeout = 30000)
    fun dataChannelCertificateHostnameMatchSucceeds() {
        withTempDir { tempDir ->
            val controlIdentity = generateIdentity(
                tempDir = tempDir,
                fileName = "control.p12",
                dname = "CN=localhost",
                san = "dns:localhost,ip:127.0.0.1"
            )
            val dataMatchIdentity = generateIdentity(
                tempDir = tempDir,
                fileName = "data-match.p12",
                dname = "CN=localhost",
                san = "dns:localhost,ip:127.0.0.1"
            )
            val testTm = trustManagerFor(controlIdentity.cert, dataMatchIdentity.cert)

            FakeImplicitFtpsServer(
                controlSslContext = controlIdentity.sslContext,
                dataSslContext = dataMatchIdentity.sslContext
            ).use { server ->
                val client = FtpClientFactory.create(
                    config = configFor(ProtocolType.FTPS, host = "localhost", port = server.port),
                    baseTrustManager = testTm
                ) as FTPSClient
                client.connectTimeout = 5000
                client.defaultTimeout = 5000
                client.setDataTimeout(Duration.ofSeconds(5))
                try {
                    client.connect("localhost", server.port)
                    client.soTimeout = 5000
                    client.enterLocalPassiveMode() // connect() mereset ke mode aktif; produksi juga mengulang ini setelah connect
                    assertTrue("Login kontrol harus berhasil", client.login("u", "p"))
                    client.execPBSZ(0L)
                    client.execPROT("P")

                    val names = client.listNames()
                    assertNotNull("listNames() seharusnya mengembalikan daftar file", names)
                    assertEquals(listOf("file1.txt"), names!!.toList())
                    assertFalse(
                        "Handshake kanal data seharusnya tidak gagal",
                        server.dataHandshakeFailed.get()
                    )
                } finally {
                    runCatching { client.logout() }
                    runCatching { client.disconnect() }
                }
            }
        }
    }

    @Test(timeout = 30000)
    fun defaultPlatformTrustManagerRejectsSelfSignedFakeServer() {
        withTempDir { tempDir ->
            val selfSignedIdentity = generateIdentity(
                tempDir = tempDir,
                fileName = "self-signed.p12",
                dname = "CN=localhost",
                san = "dns:localhost,ip:127.0.0.1"
            )

            FakeImplicitFtpsServer(
                controlSslContext = selfSignedIdentity.sslContext,
                dataSslContext = selfSignedIdentity.sslContext
            ).use { server ->
                val client = FtpClientFactory.create(
                    configFor(ProtocolType.FTPS, host = "localhost", port = server.port)
                )
                client.connectTimeout = 5000
                client.defaultTimeout = 5000
                try {
                    var thrown: Throwable? = null
                    try {
                        client.connect("localhost", server.port)
                    } catch (e: Throwable) {
                        thrown = e
                    }
                    if (thrown == null) {
                        fail("Server self-signed seharusnya ditolak oleh platform trust manager")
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
    }

    private data class TlsIdentity(
        val cert: X509Certificate,
        val sslContext: SSLContext
    )

    private fun withTempDir(block: (Path) -> Unit) {
        val tempDir = Files.createTempDirectory("ftps-data-host-test-")
        try {
            block(tempDir)
        } finally {
            runCatching { tempDir.toFile().deleteRecursively() }
        }
    }

    private fun generateIdentity(
        tempDir: Path,
        fileName: String,
        dname: String,
        san: String
    ): TlsIdentity {
        val javaHome = System.getProperty("java.home").orEmpty()
        val keytoolFile = File(javaHome, "bin/keytool")
        Assume.assumeTrue("keytool tidak ditemukan di $keytoolFile", keytoolFile.isFile)

        val keystorePath = tempDir.resolve(fileName)
        val process = ProcessBuilder(
            keytoolFile.absolutePath,
            "-genkeypair",
            "-alias", "t",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "2",
            "-dname", dname,
            "-ext", "SAN=$san",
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

        val storeChars = TEST_STORE_PASSWORD.toCharArray()
        val keyStore = KeyStore.getInstance("PKCS12")
        Files.newInputStream(keystorePath).use { input ->
            keyStore.load(input, storeChars)
        }
        val cert = keyStore.getCertificate("t") as X509Certificate

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, storeChars)
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(kmf.keyManagers, null, null)

        return TlsIdentity(cert = cert, sslContext = sslContext)
    }

    private fun trustManagerFor(vararg certs: X509Certificate): X509TrustManager {
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType())
        trustStore.load(null, null)
        certs.forEachIndexed { index, cert ->
            trustStore.setCertificateEntry("trusted-$index", cert)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(trustStore)
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    private fun plainTrustManagerFor(vararg certs: X509Certificate): X509TrustManager {
        val delegate = trustManagerFor(*certs)
        return object : X509TrustManager {
            @Throws(CertificateException::class)
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {
                delegate.checkClientTrusted(chain, authType)
            }

            @Throws(CertificateException::class)
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
                delegate.checkServerTrusted(chain, authType)
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = delegate.acceptedIssuers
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

    /**
     * Fake server FTPS implicit minimal di 127.0.0.1 dengan sertifikat kontrol dan kanal data
     * yang dapat dibedakan untuk menguji verifikasi hostname pada jalur kanal data.
     */
    private class FakeImplicitFtpsServer(
        controlSslContext: SSLContext,
        private val dataSslContext: SSLContext
    ) : AutoCloseable {

        val dataHandshakeFailed = AtomicBoolean(false)

        private val controlServerSocket: SSLServerSocket =
            controlSslContext.serverSocketFactory.createServerSocket(
                0,
                1,
                InetAddress.getByName("127.0.0.1")
            ) as SSLServerSocket

        val port: Int
            get() = controlServerSocket.localPort

        private val workerThread: Thread = Thread(::runLoop, "fake-implicit-ftps-server").apply {
            isDaemon = true
            start()
        }

        private fun runLoop() {
            var pendingDataServer: SSLServerSocket? = null
            try {
                controlServerSocket.accept().use { accepted ->
                    val controlSocket = accepted as SSLSocket
                    controlSocket.soTimeout = 5000
                    controlSocket.startHandshake()

                    val reader = BufferedReader(
                        InputStreamReader(controlSocket.inputStream, Charsets.UTF_8)
                    )
                    val writer = BufferedWriter(
                        OutputStreamWriter(controlSocket.outputStream, Charsets.UTF_8)
                    )

                    fun sendLine(line: String) {
                        writer.write(line)
                        writer.write("\r\n")
                        writer.flush()
                    }

                    sendLine("220 ready")

                    while (true) {
                        val line = reader.readLine() ?: break
                        val cmd = line.trim().substringBefore(' ').uppercase(Locale.ROOT)
                        when (cmd) {
                            "USER" -> sendLine("331 ok")
                            "PASS" -> sendLine("230 ok")
                            "PBSZ" -> sendLine("200 ok")
                            "PROT" -> sendLine("200 ok")
                            "TYPE" -> sendLine("200 ok")
                            "PASV" -> {
                                runCatching { pendingDataServer?.close() }
                                val ds = dataSslContext.serverSocketFactory.createServerSocket(
                                    0,
                                    1,
                                    InetAddress.getByName("127.0.0.1")
                                ) as SSLServerSocket
                                ds.soTimeout = 5000
                                pendingDataServer = ds
                                val dataPort = ds.localPort
                                val p1 = dataPort / 256
                                val p2 = dataPort % 256
                                sendLine("227 Entering Passive Mode (127,0,0,1,$p1,$p2)")
                            }
                            "NLST", "LIST" -> {
                                val ds = pendingDataServer
                                pendingDataServer = null
                                if (ds == null) {
                                    sendLine("425 no passive listener")
                                } else {
                                    sendLine("150 opening")
                                    try {
                                        ds.accept().use { dataAccepted ->
                                            val dataSocket = dataAccepted as SSLSocket
                                            dataSocket.soTimeout = 5000
                                            dataSocket.startHandshake()
                                            dataSocket.outputStream.write(
                                                "file1.txt\r\n".toByteArray(Charsets.UTF_8)
                                            )
                                            dataSocket.outputStream.flush()
                                        }
                                        sendLine("226 done")
                                    } catch (_: Throwable) {
                                        dataHandshakeFailed.set(true)
                                        runCatching { sendLine("425 data tls failed") }
                                    } finally {
                                        runCatching { ds.close() }
                                    }
                                }
                            }
                            "QUIT" -> {
                                sendLine("221 bye")
                                break
                            }
                            else -> sendLine("200 ok")
                        }
                    }
                }
            } catch (_: Throwable) {
                // Socket ditutup saat cleanup atau handshake ditolak klien.
            } finally {
                runCatching { pendingDataServer?.close() }
            }
        }

        override fun close() {
            runCatching { controlServerSocket.close() }
            runCatching { workerThread.join(1000) }
        }
    }

    private companion object {
        const val TEST_STORE_PASSWORD = "changeit"
    }
}
