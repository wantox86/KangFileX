package com.wantox86.kangfilex.data.ftp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.PKIXReason
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLProtocolException

class TlsFailureClassifierTest {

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

    @Test
    fun certificateExpiredExceptionClassifiesAsExpired() {
        val error = CertificateExpiredException("NotAfter: Fri Jan 31 00:00:00 UTC 2020")

        assertEquals(TlsFailureKind.EXPIRED, TlsFailureClassifier.classify(collectCauses(error)))
    }

    @Test
    fun certificateNotYetValidExceptionClassifiesAsExpired() {
        val error = CertificateNotYetValidException("NotBefore: Fri Jan 31 00:00:00 UTC 2099")

        assertEquals(TlsFailureKind.EXPIRED, TlsFailureClassifier.classify(collectCauses(error)))
    }

    @Test
    fun certPathValidatorExceptionWithExpiredAndNotYetValidReasonsClassifyAsExpired() {
        val expiredCause = CertificateExpiredException("NotAfter: Fri Jan 31 00:00:00 UTC 2020")
        val expired = CertPathValidatorException(
            "validity check failed",
            expiredCause,
            null,
            -1,
            CertPathValidatorException.BasicReason.EXPIRED
        )
        val notYetValid = CertPathValidatorException(
            "validity check failed",
            null,
            null,
            -1,
            CertPathValidatorException.BasicReason.NOT_YET_VALID
        )

        assertEquals(TlsFailureKind.EXPIRED, TlsFailureClassifier.classify(collectCauses(expired)))
        assertEquals(TlsFailureKind.EXPIRED, TlsFailureClassifier.classify(collectCauses(notYetValid)))
    }

    @Test
    fun sslHandshakeWrappingCertificateExceptionWithNotAfterMessageClassifiesAsExpired() {
        val error = SSLHandshakeException("handshake").apply {
            initCause(CertificateException("NotAfter: Fri Jan 31 00:00:00 UTC 2020"))
        }

        assertEquals(TlsFailureKind.EXPIRED, TlsFailureClassifier.classify(collectCauses(error)))
    }

    @Test
    fun certificateExceptionWithPkixPathBuildingFailedClassifiesAsUntrusted() {
        val error = CertificateException(
            "PKIX path building failed: sun.security.provider.certpath.SunCertPathBuilderException: " +
                "unable to find valid certification path to requested target"
        )

        assertEquals(TlsFailureKind.UNTRUSTED, TlsFailureClassifier.classify(collectCauses(error)))
    }

    @Test
    fun certPathBuilderExceptionInsideSslHandshakeClassifiesAsUntrusted() {
        val error = SSLHandshakeException("Handshake failed").apply {
            initCause(CertPathBuilderException("x"))
        }

        assertEquals(TlsFailureKind.UNTRUSTED, TlsFailureClassifier.classify(collectCauses(error)))
    }

    @Test
    fun certPathValidatorExceptionWithNoTrustAnchorOrMessageOnlyClassifiesAsUntrusted() {
        val withReason = CertPathValidatorException(
            "Trust anchor for certification path not found.",
            null,
            null,
            -1,
            PKIXReason.NO_TRUST_ANCHOR
        )
        val messageOnly = CertPathValidatorException("Trust anchor for certification path not found.")

        assertEquals(TlsFailureKind.UNTRUSTED, TlsFailureClassifier.classify(collectCauses(withReason)))
        assertEquals(TlsFailureKind.UNTRUSTED, TlsFailureClassifier.classify(collectCauses(messageOnly)))
    }

    @Test
    fun nonTlsAndGenericTlsErrorsClassifyAsOther() {
        assertEquals(
            TlsFailureKind.OTHER,
            TlsFailureClassifier.classify(collectCauses(SocketException("Connection reset")))
        )
        assertEquals(
            TlsFailureKind.OTHER,
            TlsFailureClassifier.classify(collectCauses(SocketTimeoutException("Read timed out")))
        )
        assertEquals(
            TlsFailureKind.OTHER,
            TlsFailureClassifier.classify(collectCauses(IOException("certificate expired")))
        )
        assertEquals(
            TlsFailureKind.OTHER,
            TlsFailureClassifier.classify(collectCauses(IOException("PKIX path building failed")))
        )
        assertEquals(
            TlsFailureKind.OTHER,
            TlsFailureClassifier.classify(collectCauses(SSLHandshakeException("Handshake failed")))
        )
        assertEquals(
            TlsFailureKind.OTHER,
            TlsFailureClassifier.classify(collectCauses(CertificateException("Signature does not match")))
        )
        assertEquals(
            TlsFailureKind.OTHER,
            TlsFailureClassifier.classify(
                collectCauses(
                    CertPathValidatorException(
                        "revoked",
                        null,
                        null,
                        -1,
                        CertPathValidatorException.BasicReason.REVOKED
                    )
                )
            )
        )
        assertEquals(TlsFailureKind.OTHER, TlsFailureClassifier.classify(emptyList()))
    }

    @Test
    fun expiredTakesPrecedenceOverUntrustedInSameCauseChain() {
        val expiredCause = CertPathValidatorException(
            "validity check failed",
            null,
            null,
            -1,
            CertPathValidatorException.BasicReason.EXPIRED
        )
        val wrapped = SSLHandshakeException(
            "PKIX path building failed: unable to find valid certification path"
        ).apply {
            initCause(expiredCause)
        }

        assertEquals(TlsFailureKind.EXPIRED, TlsFailureClassifier.classify(collectCauses(wrapped)))
    }

    @Test
    fun protocolMismatchExceptionsClassifyAsProtocol() {
        assertEquals(
            TlsFailureKind.PROTOCOL,
            TlsFailureClassifier.classify(collectCauses(SSLProtocolException("Wrong version number")))
        )
        assertEquals(
            TlsFailureKind.PROTOCOL,
            TlsFailureClassifier.classify(collectCauses(SSLException("530 Login incorrect")))
        )
        assertEquals(
            TlsFailureKind.PROTOCOL,
            TlsFailureClassifier.classify(collectCauses(SSLException("Not an SSL/TLS record")))
        )
    }

    @Test
    fun nonProtocolErrorsDoNotClassifyAsProtocol() {
        assertEquals(
            TlsFailureKind.OTHER,
            TlsFailureClassifier.classify(collectCauses(SocketException("Connection reset")))
        )
        assertEquals(
            TlsFailureKind.OTHER,
            TlsFailureClassifier.classify(collectCauses(SSLHandshakeException("Handshake failed")))
        )
        assertEquals(
            TlsFailureKind.OTHER,
            TlsFailureClassifier.classify(collectCauses(SSLHandshakeException("530 Login incorrect")))
        )
    }

    @Test
    fun tlsFailureChainSummaryLogsOnlyClassNamesWithoutSensitiveMessages() {
        val summary = tlsFailureChainSummary(
            listOf(
                SSLHandshakeException("rahasia-host.example:990 password=xyz"),
                CertificateException("CN=secret-cert")
            )
        )

        assertEquals(
            "TLS failure chain: javax.net.ssl.SSLHandshakeException <- java.security.cert.CertificateException",
            summary
        )
        assertFalse(summary.contains("rahasia"))
        assertFalse(summary.contains("password"))
        assertFalse(summary.contains("secret-cert"))
    }

    @Test
    fun tlsFailureChainSummaryTruncatesChainToEightEntries() {
        val chain = List(12) { index ->
            if (index % 2 == 0) SSLException("msg-$index") else IOException("io-$index")
        }

        val summary = tlsFailureChainSummary(chain)
        val separatorCount = summary.split(" <- ").size - 1

        assertEquals(7, separatorCount)
    }

    @Test
    fun unableToParseTlsPacketHeaderClassifiesAsProtocolCaseInsensitively() {
        assertEquals(
            TlsFailureKind.PROTOCOL,
            TlsFailureClassifier.classify(
                collectCauses(SSLException("Unable to parse TLS packet header"))
            )
        )
        assertEquals(
            TlsFailureKind.PROTOCOL,
            TlsFailureClassifier.classify(
                collectCauses(SSLException("UNABLE TO PARSE TLS PACKET HEADER"))
            )
        )
    }

    @Test
    fun unableToParseTlsPacketHeaderWithCertificateExceptionCauseClassifiesAsOther() {
        val error = SSLException("Unable to parse TLS packet header").apply {
            initCause(CertificateException("x"))
        }

        assertEquals(TlsFailureKind.OTHER, TlsFailureClassifier.classify(collectCauses(error)))
    }

    @Test
    fun unrelatedSslExceptionMessageClassifiesAsOther() {
        assertEquals(
            TlsFailureKind.OTHER,
            TlsFailureClassifier.classify(collectCauses(SSLException("Something else")))
        )
    }
}
