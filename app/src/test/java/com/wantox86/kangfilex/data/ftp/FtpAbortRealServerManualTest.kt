package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.AbortIoOnCancel
import com.wantox86.kangfilex.domain.vfs.AbortableStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/**
 * KF-38: membuktikan abort pada FTPClient commons-net ASLI melepas I/O yang blocking. Server pyftpdlib nyata
 * dibekukan dengan SIGSTOP (soket tetap terbuka, tanpa RST/FIN). Hanya jalan bila env KF_FTP_IT_PYTHON berisi
 * path python yang punya pyftpdlib + pyopenssl; butuh `openssl` dan `kill` (Unix).
 *
 * Batas: TLS memakai JSSE JDK, bukan Conscrypt Android.
 */
class FtpAbortRealServerManualTest {

    @get:Rule val tmp = TemporaryFolder()

    private var server: Process? = null
    private var serverPid = ""
    private val user = "it" + UUID.randomUUID().toString().take(6)
    private val pass = UUID.randomUUID().toString()

    @After fun stop() {
        server?.let { signal("CONT"); it.destroy(); it.waitFor() }
    }

    @Test(timeout = 120000) fun plainDownload() = download(ProtocolType.FTP)
    @Test(timeout = 120000) fun explicitTlsDownload() = download(ProtocolType.FTPES)
    @Test(timeout = 120000) fun implicitTlsDownload() = download(ProtocolType.FTPS)
    @Test(timeout = 120000) fun plainUpload() = upload(ProtocolType.FTP)
    @Test(timeout = 120000) fun explicitTlsUpload() = upload(ProtocolType.FTPES)
    @Test(timeout = 120000) fun implicitTlsUpload() = upload(ProtocolType.FTPS)
    @Test(timeout = 120000) fun plainControlPhases() = controlPhases(ProtocolType.FTP)
    @Test(timeout = 120000) fun explicitTlsControlPhases() = controlPhases(ProtocolType.FTPES)
    @Test(timeout = 120000) fun implicitTlsControlPhases() = controlPhases(ProtocolType.FTPS)

    private fun download(protocol: ProtocolType) {
        val (config, connector) = start(protocol)
        val conn = connector.open(config, pass)
        val stream = FtpInputStream(conn.retrieveStream("/big.bin"), conn, ownsConnection = true)
        stallAndAbort("$protocol download", stream) { progress ->
            val buf = ByteArray(8192)
            while (true) {
                val n = stream.read(buf)
                if (n == -1) break
                progress.addAndGet(n.toLong())
            }
        }
        stream.close()
    }

    private fun upload(protocol: ProtocolType) {
        val (config, connector) = start(protocol)
        val conn = connector.open(config, pass)
        val stream = FtpOutputStream(conn.storeStream("/up.bin", true), conn, ownsConnection = true)
        stallAndAbort("$protocol upload", stream) { progress ->
            val buf = ByteArray(8192)
            while (true) {
                stream.write(buf, 0, buf.size)
                progress.addAndGet(buf.size.toLong())
            }
        }
        runCatching { stream.close() }
    }

    /** Jalankan [io] di thread lain, bekukan server, pastikan I/O menggantung, lalu abort dan ukur pelepasannya. */
    private fun stallAndAbort(label: String, stream: AbortableStream, io: (AtomicLong) -> Unit) {
        val progress = AtomicLong()
        var error: Throwable? = null
        val worker = thread { try { io(progress) } catch (t: Throwable) { error = t } }
        while (progress.get() < 32 * 1024 && worker.isAlive) Thread.sleep(20)
        signal("STOP")
        var last = -1L
        while (last != progress.get()) { // tunggu buffer soket habis/penuh
            last = progress.get()
            Thread.sleep(1500)
        }
        assertTrue("I/O harus menggantung, error=$error", worker.isAlive)
        val start = System.nanoTime()
        stream.abort()
        val abortMs = (System.nanoTime() - start) / 1_000_000
        worker.join(5000)
        val ms = (System.nanoTime() - start) / 1_000_000
        if (worker.isAlive) println("STUCK $label " + worker.stackTrace.take(25).joinToString(" | "))
        assertFalse("I/O tidak lepas setelah abort", worker.isAlive)
        assertTrue("error=$error", error is java.io.IOException)
        println("$label released in $ms ms (abort() $abortMs ms): ${error!!.javaClass.simpleName}")
    }

    /** Server beku: delete cleanup, buka stream (menunggu balasan), dan connect baru semuanya harus bisa dibatalkan. */
    private fun controlPhases(protocol: ProtocolType) = runBlocking {
        val (config, connector) = start(protocol)
        val cases: List<Pair<String, suspend (FtpVfsProvider) -> Unit>> = listOf(
            "cleanup delete" to { p -> p.delete("/big.bin", false) },
            "connect (banner/handshake)" to { p -> p.openInputStream("/big.bin").close() }
        )
        for ((name, op) in cases) {
            val provider = FtpVfsProvider(config, pass, connector)
            provider.connect().getOrThrow()
            signal("STOP")
            val scope = CoroutineScope(Dispatchers.IO + AbortIoOnCancel)
            val job = scope.launch { op(provider) }
            assertCancelReleases("$protocol $name", job)
            scope.cancel()
            signal("CONT")
        }
        // Menunggu balasan setelah login (PASV/150) pada koneksi data: koneksi dibuat dulu, server dibekukan sesudahnya.
        val ready = java.util.concurrent.CountDownLatch(1)
        val frozen = java.util.concurrent.CountDownLatch(1)
        val pausing = FtpConnector { c, s ->
            val real = connector.open(c, s)
            object : FtpConnection by real {
                override fun retrieveStream(path: String): java.io.InputStream {
                    ready.countDown()
                    frozen.await()
                    return real.retrieveStream(path)
                }
            }
        }
        val provider = FtpVfsProvider(config, pass, pausing)
        val job = launch(Dispatchers.IO) { provider.openInputStream("/big.bin").close() }
        kotlinx.coroutines.withContext(Dispatchers.IO) { ready.await() }
        signal("STOP")
        frozen.countDown()
        assertCancelReleases("$protocol menunggu 150", job)
    }

    private suspend fun assertCancelReleases(name: String, job: Job) {
        kotlinx.coroutines.delay(1500)
        assertTrue("$name harus menggantung", job.isActive)
        val start = System.nanoTime()
        job.cancel()
        val done = withTimeoutOrNull(5000) { job.join() }
        assertTrue("$name tidak lepas setelah cancel", done != null)
        println("$name released in ${(System.nanoTime() - start) / 1_000_000} ms")
    }

    private fun start(protocol: ProtocolType): Pair<ServerConfig, CommonsNetFtpConnector> {
        val root = tmp.newFolder("root")
        File(root, "big.bin").writeBytes(ByteArray(32 * 1024 * 1024))
        val cert = tmp.newFile("cert.pem")
        val key = tmp.newFile("key.pem")
        run(
            "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-subj", "/CN=127.0.0.1",
            "-addext", "subjectAltName=IP:127.0.0.1", "-keyout", key.path, "-out", cert.path
        )
        val script = File(javaClass.classLoader!!.getResource("ftp_it_server.py")!!.toURI())
        val mode = when (protocol) {
            ProtocolType.FTPES -> "ftpes"
            ProtocolType.FTPS -> "ftps"
            else -> "plain"
        }
        // android.jar tidak punya Process.pid(): pid dicatat shell lalu shell diganti python (exec).
        val pidFile = tmp.newFile("server.pid")
        val process = ProcessBuilder(
            "/bin/sh", "-c", "echo \$\$ > \"\$0\"; exec \"\$@\"", pidFile.path,
            System.getenv("KF_FTP_IT_PYTHON")!!, "-I", script.path, mode, root.path, cert.path, key.path
        ).apply {
            environment()["KF_IT_USER"] = user
            environment()["KF_IT_PASS"] = pass
            redirectError(tmp.newFile("server.log"))
        }.start()
        server = process
        val port = process.inputStream.bufferedReader().readLine().toInt()
        serverPid = pidFile.readText().trim()

        val certificate = cert.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("it", certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(store) }.trustManagers.filterIsInstance<X509TrustManager>().first()
        val config = ServerConfig("it", "IT", protocol, "127.0.0.1", port, username = user)
        // Data timeout panjang: pelepasan cepat hanya mungkin karena abort.
        return config to CommonsNetFtpConnector(trust, 120_000L)
    }

    private fun signal(name: String) = run("kill", "-$name", serverPid)

    private fun run(vararg command: String) {
        val log = tmp.newFile()
        val p = ProcessBuilder(*command).redirectErrorStream(true).start()
        p.inputStream.use { input -> log.outputStream().use { input.copyTo(it) } }
        check(p.waitFor() == 0) { "${command[0]} gagal: ${log.readText()}" }
    }
}
