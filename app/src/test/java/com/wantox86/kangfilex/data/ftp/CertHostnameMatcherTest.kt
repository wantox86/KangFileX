package com.wantox86.kangfilex.data.ftp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.X509Certificate

class CertHostnameMatcherTest {

    @Test
    fun dnsSanExactAndEmptyHost() {
        val cert = certWith(dname = "CN=ftp.example.test", san = "dns:ftp.example.test")

        assertTrue(CertHostnameMatcher.matches("ftp.example.test", cert))
        assertTrue(CertHostnameMatcher.matches("FTP.Example.Test", cert))
        assertTrue(CertHostnameMatcher.matches("ftp.example.test.", cert))
        assertTrue(CertHostnameMatcher.matches("  ftp.example.test  ", cert))

        assertFalse(CertHostnameMatcher.matches("other.example.test", cert))
        assertFalse(CertHostnameMatcher.matches("example.test", cert))
        assertFalse(CertHostnameMatcher.matches("evil.com", cert))
        assertFalse(CertHostnameMatcher.matches("", cert))
        assertFalse(CertHostnameMatcher.matches("   ", cert))
    }

    @Test
    fun wildcardSanRules() {
        val wildcardCert = certWith(dname = "CN=*.example.test", san = "dns:*.example.test")
        assertTrue(CertHostnameMatcher.matches("ftp.example.test", wildcardCert))
        assertTrue(CertHostnameMatcher.matches("FTP.Example.Test.", wildcardCert))
        assertFalse(CertHostnameMatcher.matches("a.b.example.test", wildcardCert))
        assertFalse(CertHostnameMatcher.matches("example.test", wildcardCert))
        assertFalse(CertHostnameMatcher.matches(".example.test", wildcardCert))
        assertFalse(CertHostnameMatcher.matches("127.0.0.1", wildcardCert))

        val tooBroadWildcard = certWith(dname = "CN=*.test", san = "dns:*.test")
        assertFalse(CertHostnameMatcher.matches("example.test", tooBroadWildcard))
        assertFalse(CertHostnameMatcher.matches("a.example.test", tooBroadWildcard))
    }

    @Test
    fun ipSanAndCnFallbackBehavior() {
        val ipOnlySanCert = certWith(dname = "CN=localhost", san = "ip:127.0.0.1")
        assertTrue(CertHostnameMatcher.matches("127.0.0.1", ipOnlySanCert))
        assertFalse(CertHostnameMatcher.matches("127.0.0.2", ipOnlySanCert))
        // Tidak ada SAN dNSName -> host DNS fallback ke CN
        assertTrue(CertHostnameMatcher.matches("localhost", ipOnlySanCert))
        assertFalse(CertHostnameMatcher.matches("other.local", ipOnlySanCert))
    }

    @Test
    fun dnsSanDisablesCnFallback() {
        val cert = certWith(dname = "CN=cn.example.test", san = "dns:ftp.example.test")
        assertTrue(CertHostnameMatcher.matches("ftp.example.test", cert))
        assertFalse(CertHostnameMatcher.matches("cn.example.test", cert))
    }

    @Test
    fun cnFallbackWhenNoSanPresent() {
        val legacyCert = certWith(dname = "CN=legacy.example.test", san = null)
        assertTrue(CertHostnameMatcher.matches("legacy.example.test", legacyCert))
        assertTrue(CertHostnameMatcher.matches("LEGACY.EXAMPLE.TEST", legacyCert))
        assertFalse(CertHostnameMatcher.matches("other.example.test", legacyCert))
    }

    @Test
    fun ipLiteralNeverMatchesDnsSanOrWildcard() {
        val dnsIpCert = certWith(dname = "CN=127.0.0.1", san = "dns:127.0.0.1,dns:*.0.0.1")
        assertFalse(CertHostnameMatcher.matches("127.0.0.1", dnsIpCert))
    }

    @Test
    fun ipv6SanMatchesNormalizedAndBracketedForms() {
        val ipv6Cert = certWith(dname = "CN=ipv6.example.test", san = "ip:::1")
        assertTrue(CertHostnameMatcher.matches("::1", ipv6Cert))
        assertTrue(CertHostnameMatcher.matches("[::1]", ipv6Cert))
        assertTrue(CertHostnameMatcher.matches("0:0:0:0:0:0:0:1", ipv6Cert))
        assertFalse(CertHostnameMatcher.matches("::2", ipv6Cert))
        assertFalse(CertHostnameMatcher.matches("[::2]", ipv6Cert))
        assertFalse(CertHostnameMatcher.matches("::1%lo0", ipv6Cert))
    }

    private fun certWith(dname: String, san: String?): X509Certificate {
        val javaHome = System.getProperty("java.home").orEmpty()
        val keytoolFile = File(javaHome, "bin/keytool")
        Assume.assumeTrue("keytool tidak ditemukan di $keytoolFile", keytoolFile.isFile)

        val tempDir = Files.createTempDirectory("cert-matcher-test-")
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
