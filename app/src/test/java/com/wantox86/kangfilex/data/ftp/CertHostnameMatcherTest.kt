package com.wantox86.kangfilex.data.ftp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.math.BigInteger
import java.nio.file.Files
import java.security.KeyStore
import java.security.Principal
import java.security.PublicKey
import java.security.cert.CertificateParsingException
import java.security.cert.X509Certificate
import java.util.Date
import javax.security.auth.x500.X500Principal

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
        // SAN ada -> CN diabaikan
        assertFalse(CertHostnameMatcher.matches("localhost", ipOnlySanCert))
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

    @Test
    fun sanParsingExceptionFailsClosedWithoutCnFallback() {
        val cert = FakeCert(
            sans = null,
            subjectDn = "CN=ftp.example.test",
            throwOnSan = true
        )
        assertFalse(CertHostnameMatcher.matches("ftp.example.test", cert))
    }

    @Test
    fun trailingDotOnHostAndSanAndRejectDoubleDot() {
        val certNoDot = FakeCert(
            sans = listOf(listOf(2, "ftp.example.test")),
            subjectDn = "CN=ftp.example.test"
        )
        assertTrue(CertHostnameMatcher.matches("ftp.example.test.", certNoDot))
        assertFalse(CertHostnameMatcher.matches("ftp.example.test..", certNoDot))

        val certWithTrailingDot = FakeCert(
            sans = listOf(listOf(2, "ftp.example.test.")),
            subjectDn = "CN=ftp.example.test"
        )
        assertTrue(CertHostnameMatcher.matches("ftp.example.test", certWithTrailingDot))
        assertTrue(CertHostnameMatcher.matches("ftp.example.test.", certWithTrailingDot))
        assertFalse(CertHostnameMatcher.matches("ftp.example.test..", certWithTrailingDot))

        val certWithDoubleDot = FakeCert(
            sans = listOf(listOf(2, "ftp.example.test..")),
            subjectDn = "CN=ftp.example.test"
        )
        assertFalse(CertHostnameMatcher.matches("ftp.example.test", certWithDoubleDot))
        assertFalse(CertHostnameMatcher.matches("ftp.example.test.", certWithDoubleDot))
        assertFalse(CertHostnameMatcher.matches("ftp.example.test..", certWithDoubleDot))
    }

    @Test
    fun caseInsensitiveDnsMatching() {
        val cert = FakeCert(
            sans = listOf(listOf(2, "Ftp.Example.Test")),
            subjectDn = "CN=Ftp.Example.Test"
        )
        assertTrue(CertHostnameMatcher.matches("FTP.EXAMPLE.TEST", cert))
    }

    @Test
    fun partialAndMalformedWildcardsRejected() {
        val prefixWildcard = FakeCert(
            sans = listOf(listOf(2, "f*.example.test")),
            subjectDn = "CN=f*.example.test"
        )
        assertFalse(CertHostnameMatcher.matches("ftp.example.test", prefixWildcard))
        assertFalse(CertHostnameMatcher.matches("fx.example.test", prefixWildcard))

        val doubleWildcard = FakeCert(
            sans = listOf(listOf(2, "*.*.example.test")),
            subjectDn = "CN=*.*.example.test"
        )
        assertFalse(CertHostnameMatcher.matches("a.b.example.test", doubleWildcard))

        val gluedWildcard = FakeCert(
            sans = listOf(listOf(2, "*example.test")),
            subjectDn = "CN=*example.test"
        )
        assertFalse(CertHostnameMatcher.matches("ftp.example.test", gluedWildcard))
        assertFalse(CertHostnameMatcher.matches("fxexample.test", gluedWildcard))

        val middleWildcard = FakeCert(
            sans = listOf(listOf(2, "ftp.*.example.test")),
            subjectDn = "CN=ftp.*.example.test"
        )
        assertFalse(CertHostnameMatcher.matches("ftp.x.example.test", middleWildcard))
    }

    @Test
    fun nulCharacterInSanHostOrCnIsRejected() {
        val nulSanCert = FakeCert(
            sans = listOf(listOf(2, "example.test\u0000.evil.test")),
            subjectDn = "CN=example.test"
        )
        assertFalse(CertHostnameMatcher.matches("example.test", nulSanCert))
        assertFalse(CertHostnameMatcher.matches("example.test\u0000.evil.test", nulSanCert))

        val normalSanCert = FakeCert(
            sans = listOf(listOf(2, "example.test")),
            subjectDn = "CN=example.test"
        )
        assertFalse(CertHostnameMatcher.matches("example.test\u0000", normalSanCert))
        assertFalse(CertHostnameMatcher.matches("example.test\u0000.evil.test", normalSanCert))

        val nulCnCert = FakeCert(
            sans = null,
            subjectDn = "CN=example.test\\00.evil.test"
        )
        assertFalse(CertHostnameMatcher.matches("example.test", nulCnCert))
        assertFalse(CertHostnameMatcher.matches("example.test\u0000.evil.test", nulCnCert))
    }

    @Test
    fun emailOnlySanDisablesCnFallback() {
        val cert = FakeCert(
            sans = listOf(listOf(1, "a@b.test")),
            subjectDn = "CN=ftp.example.test"
        )
        assertFalse(CertHostnameMatcher.matches("ftp.example.test", cert))
    }

    @Test
    fun cnFallbackWhenSansNullOrEmpty() {
        val emptySanCert = FakeCert(
            sans = emptyList(),
            subjectDn = "CN=legacy.example.test"
        )
        assertTrue(CertHostnameMatcher.matches("legacy.example.test", emptySanCert))
        assertFalse(CertHostnameMatcher.matches("other.example.test", emptySanCert))

        val nullSanCert = FakeCert(
            sans = null,
            subjectDn = "CN=legacy.example.test"
        )
        assertTrue(CertHostnameMatcher.matches("legacy.example.test", nullSanCert))
        assertFalse(CertHostnameMatcher.matches("other.example.test", nullSanCert))
    }

    @Test
    fun unicodeHostMatchesPunycodeSanAndRejectsOtherSan() {
        val idnCert = FakeCert(
            sans = listOf(listOf(2, "xn--bro-hoa.example")),
            subjectDn = "CN=xn--bro-hoa.example"
        )
        assertTrue(CertHostnameMatcher.matches("büro.example", idnCert))
        assertTrue(CertHostnameMatcher.matches("  BÜRO.EXAMPLE.  ", idnCert))
        assertTrue(CertHostnameMatcher.matches("xn--bro-hoa.example", idnCert))
        assertFalse(CertHostnameMatcher.matches("例え.jp", idnCert))
        assertFalse(CertHostnameMatcher.matches("other.example", idnCert))

        val otherSanCert = FakeCert(
            sans = listOf(listOf(2, "other.example")),
            subjectDn = "CN=other.example"
        )
        assertFalse(CertHostnameMatcher.matches("büro.example", otherSanCert))
    }

    private class FakeCert(
        private val sans: Collection<List<*>>?,
        private val subjectDn: String?,
        private val throwOnSan: Boolean = false
    ) : X509Certificate() {
        @Throws(CertificateParsingException::class)
        override fun getSubjectAlternativeNames(): Collection<List<*>>? {
            if (throwOnSan) throw CertificateParsingException("uji")
            return sans
        }

        override fun getSubjectX500Principal(): X500Principal {
            return X500Principal(subjectDn ?: "O=x")
        }

        override fun checkValidity() {}
        override fun checkValidity(date: Date?) {}
        override fun getVersion(): Int = 3
        override fun getSerialNumber(): BigInteger = BigInteger.ONE

        @Deprecated("Deprecated in Java")
        override fun getIssuerDN(): Principal = subjectX500Principal

        @Deprecated("Deprecated in Java")
        override fun getSubjectDN(): Principal = subjectX500Principal

        override fun getNotBefore(): Date = Date(0)
        override fun getNotAfter(): Date = Date(Long.MAX_VALUE)
        override fun getTBSCertificate(): ByteArray = ByteArray(0)
        override fun getSignature(): ByteArray = ByteArray(0)
        override fun getSigAlgName(): String = "SHA256withRSA"
        override fun getSigAlgOID(): String = "1.2.840.113549.1.1.11"
        override fun getSigAlgParams(): ByteArray? = null
        override fun getIssuerUniqueID(): BooleanArray? = null
        override fun getSubjectUniqueID(): BooleanArray? = null
        override fun getKeyUsage(): BooleanArray? = null
        override fun getBasicConstraints(): Int = -1
        override fun getEncoded(): ByteArray = ByteArray(0)
        override fun verify(key: PublicKey?) {
            throw UnsupportedOperationException()
        }

        override fun verify(key: PublicKey?, sigProvider: String?) {
            throw UnsupportedOperationException()
        }

        override fun toString(): String = "FakeCert"
        override fun getPublicKey(): PublicKey {
            throw UnsupportedOperationException()
        }

        override fun hasUnsupportedCriticalExtension(): Boolean = false
        override fun getCriticalExtensionOIDs(): MutableSet<String>? = null
        override fun getNonCriticalExtensionOIDs(): MutableSet<String>? = null
        override fun getExtensionValue(oid: String?): ByteArray? = null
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
