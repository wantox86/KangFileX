package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class FtpsUploadIntegrityTest {

    private fun configFor(port: Int): ServerConfig = ServerConfig(
        id = "srv-ftps-upload-1",
        label = "Uji Integritas Upload FTPS",
        protocol = ProtocolType.FTPS,
        host = "localhost",
        port = port,
        passiveMode = true
    )

    private fun deterministicPayload(size: Int): ByteArray =
        ByteArray(size) { index -> ((index * 31 + 17) and 0xFF).toByte() }

    @Test(timeout = 60000)
    fun upload200KBOverImplicitFtpsSucceedsWithExactBytes() {
        withTempDir { tempDir ->
            val identity = generateIdentity(
                tempDir = tempDir,
                fileName = "ftps-normal.p12",
                dname = "CN=localhost",
                san = "dns:localhost,ip:127.0.0.1"
            )
            val testTm = trustManagerFor(identity.cert)
            val payload = deterministicPayload(UPLOAD_SIZE_BYTES)

            FakeUploadFtpsServer(
                sslContext = identity.sslContext,
                mode = ServerMode.NORMAL
            ).use { server ->
                val provider = FtpVfsProvider(
                    config = configFor(server.port),
                    secret = null,
                    connector = CommonsNetFtpConnector(testTm)
                )
                runBlocking {
                    try {
                        provider.openOutputStream("/upload-normal.bin", overwrite = true).use { out ->
                            out.write(payload)
                        }
                    } finally {
                        provider.disconnect()
                    }
                }

                val stored = server.storedFiles["/upload-normal.bin"]
                assertNotNull("Server seharusnya menyimpan berkas hasil upload", stored)
                assertArrayEquals(payload, stored)
                assertTrue("Tidak boleh ada perintah DELE untuk upload utuh", server.deletedPaths.isEmpty())
            }
        }
    }

    @Test(timeout = 60000)
    fun truncatedUploadOnServerThrowsIOExceptionAndDeletesPartialFile() {
        withTempDir { tempDir ->
            val identity = generateIdentity(
                tempDir = tempDir,
                fileName = "ftps-truncated.p12",
                dname = "CN=localhost",
                san = "dns:localhost,ip:127.0.0.1"
            )
            val testTm = trustManagerFor(identity.cert)
            val payload = deterministicPayload(UPLOAD_SIZE_BYTES)

            FakeUploadFtpsServer(
                sslContext = identity.sslContext,
                mode = ServerMode.TRUNCATED,
                truncateLimit = TRUNCATED_SIZE_BYTES
            ).use { server ->
                val provider = FtpVfsProvider(
                    config = configFor(server.port),
                    secret = null,
                    connector = CommonsNetFtpConnector(testTm)
                )
                var thrown: IOException? = null
                runBlocking {
                    try {
                        try {
                            provider.openOutputStream("/upload-terpotong.bin", overwrite = true).use { out ->
                                out.write(payload)
                            }
                        } catch (e: IOException) {
                            thrown = e
                        }
                    } finally {
                        provider.disconnect()
                    }
                }

                assertNotNull("Upload terpotong seharusnya melempar IOException", thrown)
                assertTrue(
                    "Pesan error seharusnya memuat \"Upload tidak lengkap\", tetapi mendapat: ${thrown?.message}",
                    thrown?.message?.contains("Upload tidak lengkap") == true
                )
                assertTrue(
                    "Server seharusnya mencatat DELE untuk /upload-terpotong.bin, tercatat: ${server.deletedPaths}",
                    server.deletedPaths.contains("/upload-terpotong.bin")
                )
            }
        }
    }

    @Test(timeout = 60000)
    fun upload200KBSucceedsWhenServerDoesNotSupportSize() {
        withTempDir { tempDir ->
            val identity = generateIdentity(
                tempDir = tempDir,
                fileName = "ftps-no-size.p12",
                dname = "CN=localhost",
                san = "dns:localhost,ip:127.0.0.1"
            )
            val testTm = trustManagerFor(identity.cert)
            val payload = deterministicPayload(UPLOAD_SIZE_BYTES)

            FakeUploadFtpsServer(
                sslContext = identity.sslContext,
                mode = ServerMode.UNSUPPORTED
            ).use { server ->
                val provider = FtpVfsProvider(
                    config = configFor(server.port),
                    secret = null,
                    connector = CommonsNetFtpConnector(testTm)
                )
                runBlocking {
                    try {
                        provider.openOutputStream("/upload-nosize.bin", overwrite = true).use { out ->
                            out.write(payload)
                        }
                    } finally {
                        provider.disconnect()
                    }
                }

                val stored = server.storedFiles["/upload-nosize.bin"]
                assertNotNull("Server seharusnya menyimpan berkas hasil upload", stored)
                assertArrayEquals(payload, stored)
                assertTrue("Tidak boleh ada perintah DELE saat SIZE tidak didukung", server.deletedPaths.isEmpty())
            }
        }
    }

    private enum class ServerMode {
        NORMAL,
        UNSUPPORTED,
        TRUNCATED
    }

    private data class TlsIdentity(
        val cert: X509Certificate,
        val sslContext: SSLContext
    )

    private fun withTempDir(block: (Path) -> Unit) {
        val tempDir = Files.createTempDirectory("ftps-upload-integrity-test-")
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

    /**
     * Fake server FTPS implicit di 127.0.0.1 untuk menguji integritas upload STOR,
     * perintah SIZE (normal / tidak didukung / terpotong), dan pembersihan DELE.
     */
    private class FakeUploadFtpsServer(
        private val sslContext: SSLContext,
        private val mode: ServerMode,
        private val truncateLimit: Int = TRUNCATED_SIZE_BYTES
    ) : AutoCloseable {

        val storedFiles = ConcurrentHashMap<String, ByteArray>()
        val deletedPaths = CopyOnWriteArrayList<String>()

        private val stopped = AtomicBoolean(false)

        private val controlServerSocket: SSLServerSocket =
            sslContext.serverSocketFactory.createServerSocket(
                0,
                4,
                InetAddress.getByName("127.0.0.1")
            ) as SSLServerSocket

        val port: Int
            get() = controlServerSocket.localPort

        private val workerThread: Thread = Thread(::runLoop, "fake-upload-ftps-server").apply {
            isDaemon = true
            start()
        }

        private fun runLoop() {
            while (!stopped.get()) {
                val accepted = try {
                    controlServerSocket.accept()
                } catch (_: Throwable) {
                    break
                }
                handleConnection(accepted as SSLSocket)
            }
        }

        private fun handleConnection(controlSocket: SSLSocket) {
            var pendingDataServer: SSLServerSocket? = null
            try {
                controlSocket.use { socket ->
                    socket.soTimeout = SOCKET_TIMEOUT_MS
                    socket.startHandshake()

                    val reader = BufferedReader(
                        InputStreamReader(socket.inputStream, Charsets.UTF_8)
                    )
                    val writer = BufferedWriter(
                        OutputStreamWriter(socket.outputStream, Charsets.UTF_8)
                    )

                    fun sendLine(line: String) {
                        writer.write(line)
                        writer.write("\r\n")
                        writer.flush()
                    }

                    sendLine("220 ready")

                    while (!stopped.get()) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        val cmd = trimmed.substringBefore(' ').uppercase(Locale.ROOT)
                        val arg = trimmed.substringAfter(' ', "").trim()

                        when (cmd) {
                            "USER" -> sendLine("331 ok")
                            "PASS" -> sendLine("230 ok")
                            "PBSZ" -> sendLine("200 ok")
                            "PROT" -> sendLine("200 ok")
                            "TYPE" -> sendLine("200 ok")
                            "OPTS" -> sendLine("200 ok")
                            "FEAT" -> {
                                sendLine("211-Features:")
                                sendLine("211 End")
                            }
                            "PASV" -> {
                                runCatching { pendingDataServer?.close() }
                                val ds = sslContext.serverSocketFactory.createServerSocket(
                                    0,
                                    1,
                                    InetAddress.getByName("127.0.0.1")
                                ) as SSLServerSocket
                                ds.soTimeout = SOCKET_TIMEOUT_MS
                                pendingDataServer = ds
                                val dataPort = ds.localPort
                                val p1 = dataPort / 256
                                val p2 = dataPort % 256
                                sendLine("227 Entering Passive Mode (127,0,0,1,$p1,$p2)")
                            }
                            "STOR" -> {
                                val ds = pendingDataServer
                                pendingDataServer = null
                                if (ds == null) {
                                    sendLine("425 no passive listener")
                                } else {
                                    sendLine("150 opening")
                                    try {
                                        ds.accept().use { dataAccepted ->
                                            val dataSocket = dataAccepted as SSLSocket
                                            dataSocket.soTimeout = SOCKET_TIMEOUT_MS
                                            dataSocket.startHandshake()

                                            val received = ByteArrayOutputStream()
                                            val buf = ByteArray(8192)
                                            val input = dataSocket.inputStream
                                            while (true) {
                                                val n = input.read(buf)
                                                if (n == -1) break
                                                if (mode == ServerMode.TRUNCATED) {
                                                    val remaining = truncateLimit - received.size()
                                                    if (remaining > 0) {
                                                        received.write(buf, 0, minOf(n, remaining))
                                                    }
                                                } else {
                                                    received.write(buf, 0, n)
                                                }
                                            }
                                            storedFiles[arg] = received.toByteArray()
                                        }
                                        sendLine("226 done")
                                    } catch (_: Throwable) {
                                        runCatching { sendLine("426 data stream error") }
                                    } finally {
                                        runCatching { ds.close() }
                                    }
                                }
                            }
                            "SIZE" -> {
                                if (mode == ServerMode.UNSUPPORTED) {
                                    sendLine("500 SIZE not understood")
                                } else {
                                    val stored = storedFiles[arg]
                                    if (stored != null) {
                                        sendLine("213 ${stored.size}")
                                    } else {
                                        sendLine("550 File not found")
                                    }
                                }
                            }
                            "DELE" -> {
                                deletedPaths.add(arg)
                                storedFiles.remove(arg)
                                sendLine("250 deleted")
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
                // Socket ditutup saat cleanup atau timeout.
            } finally {
                runCatching { pendingDataServer?.close() }
            }
        }

        override fun close() {
            stopped.set(true)
            runCatching { controlServerSocket.close() }
            runCatching { workerThread.join(2000) }
        }
    }

    private companion object {
        const val TEST_STORE_PASSWORD = "changeit"
        const val UPLOAD_SIZE_BYTES = 200_000
        const val TRUNCATED_SIZE_BYTES = 16_384
        const val SOCKET_TIMEOUT_MS = 10_000
    }
}
