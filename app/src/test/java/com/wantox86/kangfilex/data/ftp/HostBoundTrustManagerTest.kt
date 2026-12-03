package com.wantox86.kangfilex.data.ftp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

class HostBoundTrustManagerTest {

    @Test
    fun extendedDelegateSocketVariantDelegatesToSocketOverload() {
        val delegate = RecordingExtendedTm()
        val tm = HostBoundTrustManager(delegate, "localhost")
        val chain = arrayOf(matchingCert())

        tm.checkServerTrusted(chain, "RSA", null as Socket?)

        assertEquals(listOf("socket"), delegate.calls)
    }

    @Test
    fun extendedDelegateEngineVariantDelegatesToEngineOverload() {
        val delegate = RecordingExtendedTm()
        val tm = HostBoundTrustManager(delegate, "localhost")
        val chain = arrayOf(matchingCert())

        tm.checkServerTrusted(chain, "RSA", null as SSLEngine?)

        assertEquals(listOf("engine"), delegate.calls)
    }

    @Test
    fun extendedDelegateTwoArgVariantDelegatesToTwoArgOverload() {
        val delegate = RecordingExtendedTm()
        val tm = HostBoundTrustManager(delegate, "localhost")
        val chain = arrayOf(matchingCert())

        tm.checkServerTrusted(chain, "RSA")

        assertEquals(listOf("2arg"), delegate.calls)
    }

    @Test
    fun plainDelegateFallsBackToTwoArgForSocketAndEngine() {
        val delegate = RecordingPlainTm()
        val tm = HostBoundTrustManager(delegate, "localhost")
        val chain = arrayOf(matchingCert())

        tm.checkServerTrusted(chain, "RSA", null as Socket?)
        tm.checkServerTrusted(chain, "RSA", null as SSLEngine?)

        assertEquals(listOf("2arg", "2arg"), delegate.calls)
    }

    @Test
    fun certMismatchThrowsHostnameMismatchAfterDelegateValidation() {
        val mismatchChain = arrayOf(mismatchCert())

        val extended = RecordingExtendedTm()
        val tmExtended = HostBoundTrustManager(extended, "localhost")
        assertThrowsType<HostnameMismatchException> {
            tmExtended.checkServerTrusted(mismatchChain, "RSA")
        }
        assertThrowsType<HostnameMismatchException> {
            tmExtended.checkServerTrusted(mismatchChain, "RSA", null as Socket?)
        }
        assertThrowsType<HostnameMismatchException> {
            tmExtended.checkServerTrusted(mismatchChain, "RSA", null as SSLEngine?)
        }
        assertEquals(listOf("2arg", "socket", "engine"), extended.calls)

        val plain = RecordingPlainTm()
        val tmPlain = HostBoundTrustManager(plain, "localhost")
        assertThrowsType<HostnameMismatchException> {
            tmPlain.checkServerTrusted(mismatchChain, "RSA")
        }
        assertThrowsType<HostnameMismatchException> {
            tmPlain.checkServerTrusted(mismatchChain, "RSA", null as Socket?)
        }
        assertThrowsType<HostnameMismatchException> {
            tmPlain.checkServerTrusted(mismatchChain, "RSA", null as SSLEngine?)
        }
        assertEquals(listOf("2arg", "2arg", "2arg"), plain.calls)
    }

    @Test
    fun delegateChainRejectionPropagatesOriginalException() {
        val chainError = CertificateException("rantai ditolak")
        val delegate = RecordingExtendedTm(failWith = chainError)
        val tm = HostBoundTrustManager(delegate, "localhost")
        val chain = arrayOf(matchingCert())

        val thrown2Arg = assertThrowsType<CertificateException> {
            tm.checkServerTrusted(chain, "RSA")
        }
        assertSame(chainError, thrown2Arg)
        assertFalse(thrown2Arg is HostnameMismatchException)

        val thrownSocket = assertThrowsType<CertificateException> {
            tm.checkServerTrusted(chain, "RSA", null as Socket?)
        }
        assertSame(chainError, thrownSocket)
        assertFalse(thrownSocket is HostnameMismatchException)

        val thrownEngine = assertThrowsType<CertificateException> {
            tm.checkServerTrusted(chain, "RSA", null as SSLEngine?)
        }
        assertSame(chainError, thrownEngine)
        assertFalse(thrownEngine is HostnameMismatchException)
    }

    @Test
    fun nullSocketAndEngineStillEnforceHostnameVerification() {
        val delegate = RecordingExtendedTm()
        val tm = HostBoundTrustManager(delegate, "localhost")
        val validChain = arrayOf(matchingCert())
        val mismatchChain = arrayOf(mismatchCert())

        tm.checkServerTrusted(validChain, "RSA", null as Socket?)
        tm.checkServerTrusted(validChain, "RSA", null as SSLEngine?)

        assertThrowsType<HostnameMismatchException> {
            tm.checkServerTrusted(mismatchChain, "RSA", null as Socket?)
        }
        assertThrowsType<HostnameMismatchException> {
            tm.checkServerTrusted(mismatchChain, "RSA", null as SSLEngine?)
        }
    }

    @Test
    fun nullOrEmptyChainThrowsCertificateExceptionWithoutCallingDelegate() {
        val delegate = RecordingExtendedTm()
        val tm = HostBoundTrustManager(delegate, "localhost")
        val emptyChain = emptyArray<X509Certificate>()

        val exNull2Arg = assertThrowsType<CertificateException> {
            tm.checkServerTrusted(null, "RSA")
        }
        assertFalse(exNull2Arg is HostnameMismatchException)

        val exNullSocket = assertThrowsType<CertificateException> {
            tm.checkServerTrusted(null, "RSA", null as Socket?)
        }
        assertFalse(exNullSocket is HostnameMismatchException)

        val exNullEngine = assertThrowsType<CertificateException> {
            tm.checkServerTrusted(null, "RSA", null as SSLEngine?)
        }
        assertFalse(exNullEngine is HostnameMismatchException)

        val exEmpty2Arg = assertThrowsType<CertificateException> {
            tm.checkServerTrusted(emptyChain, "RSA")
        }
        assertFalse(exEmpty2Arg is HostnameMismatchException)

        val exEmptySocket = assertThrowsType<CertificateException> {
            tm.checkServerTrusted(emptyChain, "RSA", null as Socket?)
        }
        assertFalse(exEmptySocket is HostnameMismatchException)

        val exEmptyEngine = assertThrowsType<CertificateException> {
            tm.checkServerTrusted(emptyChain, "RSA", null as SSLEngine?)
        }
        assertFalse(exEmptyEngine is HostnameMismatchException)

        assertTrue(delegate.calls.isEmpty())
    }

    @Test
    fun expectedHostFromConfigIsUsedNotSocketHost() {
        val delegate = RecordingExtendedTm()
        val tm = HostBoundTrustManager(delegate, "evil.example.test")
        val localhostChain = arrayOf(matchingCert())

        assertThrowsType<HostnameMismatchException> {
            tm.checkServerTrusted(localhostChain, "RSA", null as Socket?)
        }
        assertThrowsType<HostnameMismatchException> {
            tm.checkServerTrusted(localhostChain, "RSA", null as SSLEngine?)
        }
        assertThrowsType<HostnameMismatchException> {
            tm.checkServerTrusted(localhostChain, "RSA")
        }
    }

    private fun matchingCert(): X509Certificate =
        certWith(dname = "CN=localhost", san = "dns:localhost,ip:127.0.0.1")

    private fun mismatchCert(): X509Certificate =
        certWith(dname = "CN=evil.example.test", san = "dns:evil.example.test")

    private inline fun <reified T : Throwable> assertThrowsType(block: () -> Unit): T {
        try {
            block()
        } catch (t: Throwable) {
            if (t is T) return t
            throw AssertionError(
                "Diharapkan ${T::class.java.simpleName}, tetapi mendapat ${t::class.java.simpleName}: ${t.message}",
                t
            )
        }
        throw AssertionError("Diharapkan ${T::class.java.simpleName}, tetapi tidak ada exception yang dilempar")
    }

    private class RecordingExtendedTm(
        private val failWith: CertificateException? = null
    ) : X509ExtendedTrustManager() {
        val calls = mutableListOf<String>()

        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
        override fun checkClientTrusted(
            chain: Array<X509Certificate>?,
            authType: String?,
            socket: Socket?
        ) {}

        override fun checkClientTrusted(
            chain: Array<X509Certificate>?,
            authType: String?,
            engine: SSLEngine?
        ) {}

        @Throws(CertificateException::class)
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
            calls.add("2arg")
            failWith?.let { throw it }
        }

        @Throws(CertificateException::class)
        override fun checkServerTrusted(
            chain: Array<X509Certificate>?,
            authType: String?,
            socket: Socket?
        ) {
            calls.add("socket")
            failWith?.let { throw it }
        }

        @Throws(CertificateException::class)
        override fun checkServerTrusted(
            chain: Array<X509Certificate>?,
            authType: String?,
            engine: SSLEngine?
        ) {
            calls.add("engine")
            failWith?.let { throw it }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private class RecordingPlainTm(
        private val failWith: CertificateException? = null
    ) : X509TrustManager {
        val calls = mutableListOf<String>()

        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}

        @Throws(CertificateException::class)
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
            calls.add("2arg")
            failWith?.let { throw it }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private fun certWith(dname: String, san: String?): X509Certificate {
        val javaHome = System.getProperty("java.home").orEmpty()
        val keytoolFile = File(javaHome, "bin/keytool")
        Assume.assumeTrue("keytool tidak ditemukan di $keytoolFile", keytoolFile.isFile)

        val tempDir = Files.createTempDirectory("host-bound-tm-test-")
        try {
            val keystorePath = tempDir.resolve("ks.p12")
            val command = mutableListOf(
                keytoolFile.absolutePath,
                "-genkeypair",
                "-alias", "t",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "2",
                "-dname", dname
            )
            if (san != null) {
                command.add("-ext")
                command.add("SAN=$san")
            }
            command.addAll(
                listOf(
                    "-keystore", keystorePath.toAbsolutePath().toString(),
                    "-storetype", "PKCS12",
                    "-storepass", TEST_STORE_PASSWORD,
                    "-keypass", TEST_STORE_PASSWORD
                )
            )
            val process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
            process.inputStream.use { it.readBytes() }
            val exitCode = process.waitFor()
            Assume.assumeTrue("keytool gagal membuat keystore uji (exit=$exitCode)", exitCode == 0)

            val keyStore = KeyStore.getInstance("PKCS12")
            Files.newInputStream(keystorePath).use { input ->
                keyStore.load(input, TEST_STORE_PASSWORD.toCharArray())
            }
            return keyStore.getCertificate("t") as X509Certificate
        } finally {
            runCatching { tempDir.toFile().deleteRecursively() }
        }
    }

    private companion object {
        const val TEST_STORE_PASSWORD = "changeit"
    }
}
