package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.PKIXReason
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class FtpTlsErrorMappingTest {

    private val connector = CommonsNetFtpConnector()

    @Test
    fun sslHandshakeWithNoSubjectAlternativeCertificateExceptionMapsToHostnameMismatch() {
        val certHost = "secret-ftp.internal.example"
        val certCause = CertificateException("No subject alternative DNS name matching $certHost found")
        val handshake = SSLHandshakeException("Handshake failed").apply { initCause(certCause) }

        val mapped = connector.mapConnectException(handshake, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
        assertFalse(mapped.message.orEmpty().contains(certHost))
        assertFalse(mapped.message.orEmpty().contains("No subject alternative"))
    }

    @Test
    fun certificateExceptionWithDoesNotMatchMapsToHostnameMismatch() {
        val certHost = "ftp.corp.example"
        // Diubah memakai kata kunci hostname karena pola generik "does not match" tanpa kata host kini ditolak.
        val error = CertificateException("Certificate hostname does not match $certHost (CN=other.example)")

        val mapped = connector.mapConnectException(error, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
        assertFalse(mapped.message.orEmpty().contains(certHost))
        assertFalse(mapped.message.orEmpty().contains("CN=other.example"))
    }

    @Test
    fun hostnameMismatchExceptionMapsToHostnameMismatchMessageWithoutLeakingHost() {
        val certHost = "ftp.rahasia.example"
        val cause = HostnameMismatchException("Sertifikat server tidak cocok dengan host '$certHost'")
        val handshake = SSLHandshakeException("TLS error").apply { initCause(cause) }

        val mapped = connector.mapConnectException(handshake, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
        assertFalse(mapped.message.orEmpty().contains(certHost))
    }

    @Test
    fun untrustedCertificatePkixFailureMapsToUntrustedTlsMessage() {
        val certError = CertificateException("PKIX path building failed: unable to find valid certification path")

        val mapped = connector.mapConnectException(certError, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_UNTRUSTED_MESSAGE, mapped.message)
        assertNotEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
        assertFalse(mapped.message.orEmpty().contains("PKIX"))
    }

    @Test
    fun expiredCertificateHandshakeFailureMapsToExpiredTlsMessage() {
        val expired = SSLHandshakeException("NotAfter expired: CN=expired.example")

        val mapped = connector.mapConnectException(expired, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_EXPIRED_MESSAGE, mapped.message)
        assertNotEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
        assertFalse(mapped.message.orEmpty().contains("expired.example"))
    }

    @Test
    fun genericHostnameVerificationPhrasesStayGeneralTlsError() {
        val notVerified = SSLHandshakeException("Hostname verification failed: peer not verified")

        val mapped = connector.mapConnectException(notVerified, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(VfsConnectionException.defaultMessage(ConnectionErrorKind.TLS_ERROR), mapped.message)
        assertNotEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
    }

    @Test
    fun jdkIpAddressSanMismatchMapsToHostnameMismatchWithoutLeakingHost() {
        val ipHost = "10.0.0.1"
        val error = CertificateException("No subject alternative names matching IP address $ipHost found")

        val mapped = connector.mapConnectException(error, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
        assertFalse(mapped.message.orEmpty().contains(ipHost))
    }

    @Test
    fun jdkNoNameMatchingCnFallbackMapsToHostnameMismatchWithoutLeakingHost() {
        val certHost = "ftp.example"
        val error = CertificateException("No name matching $certHost found")

        val mapped = connector.mapConnectException(error, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
        assertFalse(mapped.message.orEmpty().contains(certHost))
    }

    @Test
    fun conscryptOkHttpHostnameNotVerifiedMapsToHostnameMismatchWithoutLeakingHost() {
        val certHost = "ftp.example"
        val error = SSLPeerUnverifiedException("Hostname $certHost not verified")

        val mapped = connector.mapConnectException(error, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
        assertFalse(mapped.message.orEmpty().contains(certHost))
    }

    @Test
    fun expiredCertificateExceptionMapsToExpiredTlsMessage() {
        val expired = CertificateException("NotAfter: Thu Jan 01 00:00:00 UTC 2020 certificate expired")

        val mapped = connector.mapConnectException(expired, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_EXPIRED_MESSAGE, mapped.message)
        assertNotEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
        assertFalse(mapped.message.orEmpty().contains("NotAfter"))
    }

    @Test
    fun genericCertificateDoesNotMatchPinnedFingerprintMapsToGeneralTlsError() {
        val error = CertificateException("Certificate does not match the pinned fingerprint")

        val mapped = connector.mapConnectException(error, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(VfsConnectionException.defaultMessage(ConnectionErrorKind.TLS_ERROR), mapped.message)
        assertNotEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
    }

    @Test
    fun genericHandshakeSignatureDoesNotMatchMapsToGeneralTlsError() {
        val error = SSLHandshakeException("Signature does not match")

        val mapped = connector.mapConnectException(error, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(VfsConnectionException.defaultMessage(ConnectionErrorKind.TLS_ERROR), mapped.message)
        assertNotEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
    }

    @Test
    fun hostnameMismatchTakesPrecedenceOverUntrustedCertPathBuilderException() {
        val certHost = "ftp.rahasia.example"
        val untrusted = CertPathBuilderException("unable to find valid certification path")
        val mismatch = HostnameMismatchException("Sertifikat server tidak cocok dengan host '$certHost'").apply {
            initCause(untrusted)
        }
        val handshake = SSLHandshakeException("Handshake failed").apply { initCause(mismatch) }

        val mapped = connector.mapConnectException(handshake, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
        assertFalse(mapped.message.orEmpty().contains(certHost))
    }

    @Test
    fun sslHandshakeWithNoTrustAnchorMapsToUntrustedTlsMessage() {
        val validatorError = CertPathValidatorException(
            "Trust anchor for certification path not found.",
            null,
            null,
            -1,
            PKIXReason.NO_TRUST_ANCHOR
        )
        val handshake = SSLHandshakeException("Handshake failed").apply { initCause(validatorError) }

        val mapped = connector.mapConnectException(handshake, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_UNTRUSTED_MESSAGE, mapped.message)
        assertFalse(mapped.message.orEmpty().contains("Trust anchor"))
    }

    @Test
    fun certPathValidatorExpiredMapsToExpiredTlsMessage() {
        val validatorError = CertPathValidatorException(
            "validity check failed",
            null,
            null,
            -1,
            CertPathValidatorException.BasicReason.EXPIRED
        )
        val handshake = SSLHandshakeException("Handshake failed").apply { initCause(validatorError) }

        val mapped = connector.mapConnectException(handshake, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_EXPIRED_MESSAGE, mapped.message)
        assertFalse(mapped.message.orEmpty().contains("validity check failed"))
    }

    @Test
    fun nonTlsNetworkErrorsKeepTimeoutAndUnreachableMapping() {
        val timeout = connector.mapConnectException(SocketTimeoutException("Read timed out"), secret = null)
        val unreachable = connector.mapConnectException(ConnectException("Connection refused"), secret = null)

        assertEquals(ConnectionErrorKind.TIMEOUT, timeout.kind)
        assertEquals(VfsConnectionException.defaultMessage(ConnectionErrorKind.TIMEOUT), timeout.message)
        assertEquals(ConnectionErrorKind.UNREACHABLE, unreachable.kind)
        assertEquals(VfsConnectionException.defaultMessage(ConnectionErrorKind.UNREACHABLE), unreachable.message)
    }
}
