package com.wantox86.kangfilex.data.ftp

import org.junit.Assert.assertThrows
import kotlin.concurrent.thread
import java.net.ServerSocket
import java.net.NoRouteToHostException
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.PKIXReason
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException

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

    @Test
    fun jdkTimeoutExceptionMapsToTimeoutByTypeNotByClassName() {
        val mapped = connector.mapConnectException(
            java.io.IOException("wrap", java.util.concurrent.TimeoutException("timeout")),
            secret = null
        )
        assertEquals(ConnectionErrorKind.TIMEOUT, mapped.kind)
    }

    @Test
    fun realFtpConnectionClosed421MapsToTooManyConnections() {
        val mapped = connector.mapConnectException(
            org.apache.commons.net.ftp.FTPConnectionClosedException("FTP response 421 received.  Server closed connection."),
            secret = null
        )
        assertEquals(ConnectionErrorKind.UNREACHABLE, mapped.kind)
    }

    @Test
    fun remoteHostTerminatedHandshakeMapsToClosedEarlyMessage() {
        val error = SSLHandshakeException("Remote host terminated the handshake")

        val mapped = connector.mapConnectException(error, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_CLOSED_EARLY_MESSAGE, mapped.message)
    }

    @Test
    fun sslProtocolExceptionMapsToProtocolMismatchMessage() {
        val error = SSLProtocolException(
            "SSL handshake aborted: ssl=0x1: I/O error during system call, Connection reset by peer"
        )

        val mapped = connector.mapConnectException(error, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_PROTOCOL_MISMATCH_MESSAGE, mapped.message)
    }

    @Test
    fun nonSslRecordAndUnsupportedSslMessageMapToProtocolMismatchMessage() {
        val unsupported = connector.mapConnectException(
            SSLException("Unsupported or unrecognized SSL message"),
            secret = null
        )
        val nonRecord = connector.mapConnectException(
            SSLException("Not an SSL/TLS record: 220 welcome"),
            secret = null
        )

        assertEquals(ConnectionErrorKind.TLS_ERROR, unsupported.kind)
        assertEquals(TLS_PROTOCOL_MISMATCH_MESSAGE, unsupported.message)
        assertEquals(ConnectionErrorKind.TLS_ERROR, nonRecord.kind)
        assertEquals(TLS_PROTOCOL_MISMATCH_MESSAGE, nonRecord.message)
    }

    @Test
    fun directSslExceptionWithFtpErrorReplyCodeMapsToProtocolMismatchMessage() {
        val reply530 = connector.mapConnectException(SSLException("530 Login incorrect"), secret = null)
        val reply534 = connector.mapConnectException(SSLException("534 Policy requires TLS"), secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, reply530.kind)
        assertEquals(TLS_PROTOCOL_MISMATCH_MESSAGE, reply530.message)
        assertEquals(ConnectionErrorKind.TLS_ERROR, reply534.kind)
        assertEquals(TLS_PROTOCOL_MISMATCH_MESSAGE, reply534.message)
    }

    @Test
    fun sslHandshakeWrappingConnectionResetSocketExceptionMapsToClosedEarlyMessage() {
        val error = SSLHandshakeException("Handshake failed").apply {
            initCause(SocketException("Connection reset"))
        }

        val mapped = connector.mapConnectException(error, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_CLOSED_EARLY_MESSAGE, mapped.message)
    }

    @Test
    fun bareSocketExceptionConnectionResetMapsToUnreachableNotTlsProtocolMismatch() {
        val mapped = connector.mapConnectException(SocketException("Connection reset"), secret = null)

        assertEquals(ConnectionErrorKind.UNREACHABLE, mapped.kind)
        assertEquals(VfsConnectionException.defaultMessage(ConnectionErrorKind.UNREACHABLE), mapped.message)
        assertNotEquals(TLS_PROTOCOL_MISMATCH_MESSAGE, mapped.message)
    }

    @Test
    fun untrustedCertificateTakesPrecedenceOverProtocolMismatchPattern() {
        val certCause = CertificateException(
            "PKIX path building failed: unable to find valid certification path"
        )
        val handshake = SSLHandshakeException("Remote host terminated the handshake").apply {
            initCause(certCause)
        }

        val mapped = connector.mapConnectException(handshake, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_UNTRUSTED_MESSAGE, mapped.message)
    }

    @Test
    fun hostnameMismatchTakesPrecedenceOverProtocolMismatchPattern() {
        val certCause = CertificateException("No subject alternative DNS name matching x found")
        val handshake = SSLHandshakeException("Remote host terminated the handshake").apply {
            initCause(certCause)
        }

        val mapped = connector.mapConnectException(handshake, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
    }

    @Test
    fun androidConscryptNoSubjectAltNamesMatchMapsToHostnameMismatchWithoutLeakingRawMessage() {
        val certCause = CertificateException("No subjectAltNames on the certificate match")
        val handshake = SSLHandshakeException("No subjectAltNames on the certificate match").apply {
            initCause(certCause)
        }

        val mapped = connector.mapConnectException(handshake, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
        assertFalse(mapped.message.orEmpty().contains("subjectAltNames", ignoreCase = true))
    }

    @Test
    fun androidConscryptNoSubjectAltNamesMatchIsCaseInsensitive() {
        val certCause = CertificateException("NO SUBJECTALTNAMES ON THE CERTIFICATE MATCH")
        val handshake = SSLHandshakeException("NO SUBJECTALTNAMES ON THE CERTIFICATE MATCH").apply {
            initCause(certCause)
        }

        val mapped = connector.mapConnectException(handshake, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
        assertFalse(mapped.message.orEmpty().contains("subjectAltNames", ignoreCase = true))
    }

    @Test
    fun androidSelfSignedChainWithCertPathValidatorRemainsUntrustedEvenWithNoSanMessage() {
        val validatorCause = CertPathValidatorException(
            "Trust anchor for certification path not found."
        )
        val certCause = CertificateException("No subjectAltNames on the certificate match").apply {
            initCause(validatorCause)
        }
        val handshake = SSLHandshakeException("Handshake failed").apply {
            initCause(certCause)
        }

        val mapped = connector.mapConnectException(handshake, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_UNTRUSTED_MESSAGE, mapped.message)
        assertNotEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
    }

    @Test
    fun androidExpiredChainRemainsExpiredEvenWithNoSanMessage() {
        val expiredCause = CertificateExpiredException("NotAfter: x")
        val certCause = CertificateException("No subjectAltNames on the certificate match").apply {
            initCause(expiredCause)
        }
        val handshake = SSLHandshakeException("Handshake failed").apply {
            initCause(certCause)
        }

        val mapped = connector.mapConnectException(handshake, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_EXPIRED_MESSAGE, mapped.message)
        assertNotEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
    }

    @Test
    fun unrelatedCertificateExceptionInHandshakeDoesNotMapToHostnameMismatch() {
        val certCause = CertificateException("Some other failure")
        val handshake = SSLHandshakeException("Handshake failed").apply {
            initCause(certCause)
        }

        val mapped = connector.mapConnectException(handshake, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(VfsConnectionException.defaultMessage(ConnectionErrorKind.TLS_ERROR), mapped.message)
        assertNotEquals(TLS_HOSTNAME_MISMATCH_MESSAGE, mapped.message)
    }

    @Test
    fun unableToParseTlsPacketHeaderMapsToProtocolMismatchMessage() {
        val error = SSLException("Unable to parse TLS packet header")

        val mapped = connector.mapConnectException(error, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_PROTOCOL_MISMATCH_MESSAGE, mapped.message)
    }

    @Test
    fun nestedSslExceptionWithReply534MapsToProtocolMismatchMessage() {
        val error = IOException("wrapper", SSLException("534 Policy requires TLS"))

        val mapped = connector.mapConnectException(error, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_PROTOCOL_MISMATCH_MESSAGE, mapped.message)
    }

    @Test
    fun networkFailuresWrappedInSslExceptionAreNotReportedAsWrongProtocol() {
        fun wrap(cause: Throwable) = SSLHandshakeException("connection closed").apply { initCause(cause) }

        val refused = connector.mapConnectException(wrap(ConnectException("Connection refused")), secret = null)
        val noRoute = connector.mapConnectException(wrap(NoRouteToHostException("No route to host")), secret = null)
        val timeout = connector.mapConnectException(wrap(SocketTimeoutException("Read timed out")), secret = null)

        assertEquals(ConnectionErrorKind.UNREACHABLE, refused.kind)
        assertEquals(ConnectionErrorKind.UNREACHABLE, noRoute.kind)
        assertEquals(ConnectionErrorKind.TIMEOUT, timeout.kind)
        assertEquals(VfsConnectionException.defaultMessage(ConnectionErrorKind.UNREACHABLE), refused.message)
    }

    @Test
    fun certificateFailureStaysTlsErrorEvenWithNetworkCauseInChain() {
        val cert = CertificateException("PKIX path building failed", SocketTimeoutException("x"))
        val mapped = connector.mapConnectException(SSLHandshakeException("h").apply { initCause(cert) }, secret = null)

        assertEquals(ConnectionErrorKind.TLS_ERROR, mapped.kind)
        assertEquals(TLS_UNTRUSTED_MESSAGE, mapped.message)
    }

    private fun openImplicitFtps(port: Int): VfsConnectionException {
        val config = ServerConfig(
            id = "s", label = "s", host = "127.0.0.1", port = port,
            protocol = ProtocolType.FTPS, anonymous = true
        )
        return assertThrows(VfsConnectionException::class.java) { connector.open(config, null) }
    }

    @Test
    fun implicitFtpsToClosedPortIsUnreachable() {
        val port = ServerSocket(0).use { it.localPort }

        assertEquals(ConnectionErrorKind.UNREACHABLE, openImplicitFtps(port).kind)
    }

    @Test
    fun implicitFtpsAcceptedThenClosedDoesNotClaimWrongProtocol() {
        ServerSocket(0).use { server ->
            val closer = thread {
                server.accept().use { socket ->
                    socket.getInputStream().read() // tunggu ClientHello lalu tutup tanpa membalas
                    socket.shutdownOutput()
                    while (socket.getInputStream().read() != -1) Unit
                }
            }

            val mapped = openImplicitFtps(server.localPort)

            closer.join(5_000)
            assertEquals(TLS_CLOSED_EARLY_MESSAGE, mapped.message)
        }
    }

    @Test
    fun implicitFtpsToPlaintextServerStillReportsProtocolMismatch() {
        ServerSocket(0).use { server ->
            val banner = thread {
                server.accept().use { socket ->
                    socket.getOutputStream().write("220 plain FTP\r\n".toByteArray())
                    socket.getOutputStream().flush()
                    socket.shutdownOutput()
                    runCatching { while (socket.getInputStream().read() != -1) Unit }
                }
            }

            val mapped = openImplicitFtps(server.localPort)

            banner.join(5_000)
            assertEquals(TLS_PROTOCOL_MISMATCH_MESSAGE, mapped.message)
        }
    }
}
