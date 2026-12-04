package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException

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
        val error = CertificateException("Certificate subject CN=other.example does not match $certHost")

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
    fun untrustedCertificatePkixFailureMapsToGeneralTlsError() {
        val certError = CertificateException("PKIX path building failed: unable to find valid certification path")

        val mapped = connector.mapConnectException(certError, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(VfsConnectionException.defaultMessage(ConnectionErrorKind.TLS_ERROR), mapped.message)
        assertNotEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
        assertFalse(mapped.message.orEmpty().contains("PKIX"))
    }

    @Test
    fun expiredCertificateHandshakeFailureMapsToGeneralTlsError() {
        val expired = SSLHandshakeException("NotAfter expired: CN=expired.example")

        val mapped = connector.mapConnectException(expired, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(VfsConnectionException.defaultMessage(ConnectionErrorKind.TLS_ERROR), mapped.message)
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
}
