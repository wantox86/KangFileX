package com.wantox86.kangfilex.data.smb

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.auth.AuthenticationContext
import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException

class SmbAuthModeTest {

    private fun smbConfig(
        username: String? = null,
        domain: String? = null,
        anonymous: Boolean = false
    ): ServerConfig = ServerConfig(
        id = "srv-smb-auth",
        label = "Samba Uji",
        protocol = ProtocolType.SMB,
        host = "192.168.1.10",
        port = 445,
        rootPath = "/",
        username = username,
        authType = AuthType.PASSWORD,
        shareName = "guest",
        domain = domain,
        anonymous = anonymous
    )

    private fun smbApiError(
        status: NtStatus,
        command: SMB2MessageCommandCode = SMB2MessageCommandCode.SMB2_SESSION_SETUP,
        message: String = "gagal"
    ): SMBApiException = SMBApiException(status.value, command, message, null)

    @Test
    fun smbAuthAttemptsAnonymousTriesGuestThenAnonymous() {
        val attempts = smbAuthAttempts(
            config = smbConfig(username = "ignored", anonymous = true),
            secret = "pw-dummy"
        )

        assertEquals(2, attempts.size)
        assertTrue(attempts[0].isGuest())
        assertTrue(attempts[1].isAnonymous())
    }

    @Test
    fun smbAuthAttemptsBlankUsernameNonAnonymousUsesSingleGuestContext() {
        val attempts = smbAuthAttempts(
            config = smbConfig(username = "   ", anonymous = false),
            secret = null
        )

        assertEquals(1, attempts.size)
        assertTrue(attempts[0].isGuest())
    }

    @Test
    fun smbAuthAttemptsWithCredentialsUsesSingleCredentialContextWithoutGuestFallback() {
        val attempts = smbAuthAttempts(
            config = smbConfig(username = "  alice  ", domain = "  WORKGROUP  ", anonymous = false),
            secret = "pw-dummy"
        )

        assertEquals(1, attempts.size)
        val ctx = attempts[0]
        assertFalse(ctx.isGuest())
        assertFalse(ctx.isAnonymous())
        assertEquals("alice", ctx.getUsername())
        assertEquals("WORKGROUP", ctx.getDomain())
        assertArrayEquals("pw-dummy".toCharArray(), ctx.getPassword())
    }

    @Test
    fun authenticateWithFallbackRetriesOnNullPointerExceptionAndSucceeds() {
        val attempts = listOf(AuthenticationContext.guest(), AuthenticationContext.anonymous())
        var calls = 0

        val result = authenticateWithFallback(attempts) { ctx ->
            calls++
            if (calls == 1) {
                assertTrue(ctx.isGuest())
                throw NullPointerException("derivationKey is null")
            }
            assertTrue(ctx.isAnonymous())
            "sesi-ok"
        }

        assertEquals("sesi-ok", result)
        assertEquals(2, calls)
    }

    @Test
    fun authenticateWithFallbackRetriesOnLogonFailureAndSucceeds() {
        val attempts = listOf(AuthenticationContext.guest(), AuthenticationContext.anonymous())
        var calls = 0

        val result = authenticateWithFallback(attempts) {
            calls++
            if (calls == 1) {
                throw smbApiError(NtStatus.STATUS_LOGON_FAILURE)
            }
            "sesi-ok"
        }

        assertEquals("sesi-ok", result)
        assertEquals(2, calls)
    }

    @Test
    fun authenticateWithFallbackDoesNotRetryOnSocketTimeoutException() {
        val attempts = listOf(AuthenticationContext.guest(), AuthenticationContext.anonymous())
        var calls = 0
        val timeout = SocketTimeoutException("connect timed out")

        var caught: Throwable? = null
        try {
            authenticateWithFallback(attempts) {
                calls++
                throw timeout
            }
        } catch (t: Throwable) {
            caught = t
        }

        assertSame(timeout, caught)
        assertEquals(1, calls)
    }

    @Test
    fun authenticateWithFallbackDoesNotRetryOnTransportException() {
        val attempts = listOf(AuthenticationContext.guest(), AuthenticationContext.anonymous())
        var calls = 0
        val transportError = TransportException("koneksi terputus")

        var caught: Throwable? = null
        try {
            authenticateWithFallback(attempts) {
                calls++
                throw transportError
            }
        } catch (t: Throwable) {
            caught = t
        }

        assertSame(transportError, caught)
        assertEquals(1, calls)
    }

    @Test
    fun authenticateWithFallbackDoesNotRetryOnWrappedRealTransportException() {
        // Klasifikasi harus lewat `is` terhadap kelas smbj asli (R8 me-rename nama kelas di release).
        val attempts = listOf(AuthenticationContext.guest(), AuthenticationContext.anonymous())
        var calls = 0
        val wrapped = IOException("wrapper", TransportException(SocketException("Connection reset")))

        var caught: Throwable? = null
        try {
            authenticateWithFallback(attempts) {
                calls++
                throw wrapped
            }
        } catch (t: Throwable) {
            caught = t
        }

        assertSame(wrapped, caught)
        assertEquals(1, calls)
    }

    // Simulasi R8 me-rename kelas pustaka: subclass dengan nama lain tetap harus terklasifikasi lewat `is`.
    private class RenamedByR8(message: String) : TransportException(message)

    @Test
    fun authenticateWithFallbackDoesNotRetryOnRenamedTransportExceptionSubclass() {
        val attempts = listOf(AuthenticationContext.guest(), AuthenticationContext.anonymous())
        var calls = 0
        val err = RenamedByR8("koneksi terputus")
        try {
            authenticateWithFallback(attempts) {
                calls++
                throw err
            }
        } catch (_: Throwable) {
        }
        assertEquals(1, calls)
    }

    @Test
    fun mapSmbConnectFailureRenamedTransportSubclassWithTimeoutTextIsTimeout() {
        val mapped = mapSmbConnectFailure(
            RenamedByR8("Timed out waiting for response"),
            SmbConnectStage.CONNECT,
            anonymousMode = false
        )
        assertEquals(ConnectionErrorKind.TIMEOUT, mapped.kind)
    }

    @Test
    fun mapSmbConnectFailureTransportExceptionWithoutTimeoutTextIsNotTimeout() {
        val mapped = mapSmbConnectFailure(
            TransportException("Connection reset by peer"),
            SmbConnectStage.CONNECT,
            anonymousMode = false
        )
        assertFalse(mapped.kind == ConnectionErrorKind.TIMEOUT)
    }

    @Test
    fun mapSmbConnectFailureRealTransportExceptionWithTimeoutTextIsTimeout() {
        val mapped = mapSmbConnectFailure(
            TransportException("Timed out waiting for response"),
            SmbConnectStage.CONNECT,
            anonymousMode = false
        )
        assertEquals(ConnectionErrorKind.TIMEOUT, mapped.kind)
    }

    @Test
    fun authenticateWithFallbackAllFailThrowsLastWithPreviousSuppressed() {
        val attempts = listOf(AuthenticationContext.guest(), AuthenticationContext.anonymous())
        val firstError = smbApiError(NtStatus.STATUS_LOGON_FAILURE)
        val secondError = NullPointerException("derivationKey is null")
        var calls = 0

        var caught: Throwable? = null
        try {
            authenticateWithFallback(attempts) {
                calls++
                if (calls == 1) throw firstError else throw secondError
            }
        } catch (t: Throwable) {
            caught = t
        }

        assertEquals(2, calls)
        assertSame(secondError, caught)
        assertEquals(1, caught?.suppressed?.size)
        assertSame(firstError, caught?.suppressed?.first())
    }

    @Test
    fun mapSmbConnectFailureMapsTimeouts() {
        val timeoutCauses = listOf<Throwable>(
            SocketTimeoutException("timed out"),
            TimeoutException("timeout"),
            IOException("wrapped", TransportException("Read timeout"))
        )

        for (error in timeoutCauses) {
            val mapped = mapSmbConnectFailure(error, SmbConnectStage.CONNECT, anonymousMode = false)
            assertEquals(ConnectionErrorKind.TIMEOUT, mapped.kind)
            assertEquals(
                VfsConnectionException.defaultMessage(ConnectionErrorKind.TIMEOUT),
                mapped.message
            )
            assertSame(error, mapped.cause)
        }
    }

    @Test
    fun mapSmbConnectFailureMapsAuthErrorsForAnonymousAndPasswordModes() {
        val authStatuses = listOf(
            NtStatus.STATUS_LOGON_FAILURE,
            NtStatus.STATUS_PASSWORD_EXPIRED,
            NtStatus.STATUS_ACCOUNT_DISABLED,
            NtStatus.STATUS_LOGON_TYPE_NOT_GRANTED,
            NtStatus.STATUS_ACCESS_DENIED
        )

        for (status in authStatuses) {
            val err = smbApiError(status)

            val anonMapped = mapSmbConnectFailure(
                err,
                SmbConnectStage.AUTHENTICATE,
                anonymousMode = true
            )
            assertEquals(ConnectionErrorKind.AUTH_FAILED, anonMapped.kind)
            assertEquals(
                "Server menolak akses tanpa login (anonymous/guest), coba isi username dan password",
                anonMapped.message
            )
            assertSame(err, anonMapped.cause)

            val userMapped = mapSmbConnectFailure(
                err,
                SmbConnectStage.AUTHENTICATE,
                anonymousMode = false
            )
            assertEquals(ConnectionErrorKind.AUTH_FAILED, userMapped.kind)
            assertEquals("Login gagal, cek username dan password", userMapped.message)
            assertSame(err, userMapped.cause)
        }
    }

    @Test
    fun mapSmbConnectFailureMapsConnectShareErrors() {
        val badName = smbApiError(
            NtStatus.STATUS_BAD_NETWORK_NAME,
            SMB2MessageCommandCode.SMB2_TREE_CONNECT
        )
        val mappedNotFound = mapSmbConnectFailure(
            badName,
            SmbConnectStage.CONNECT_SHARE,
            anonymousMode = true
        )
        assertEquals(ConnectionErrorKind.SHARE_NOT_FOUND, mappedNotFound.kind)
        assertEquals(
            VfsConnectionException.defaultMessage(ConnectionErrorKind.SHARE_NOT_FOUND),
            mappedNotFound.message
        )

        val accessDenied = smbApiError(
            NtStatus.STATUS_ACCESS_DENIED,
            SMB2MessageCommandCode.SMB2_TREE_CONNECT
        )
        val mappedDenied = mapSmbConnectFailure(
            accessDenied,
            SmbConnectStage.CONNECT_SHARE,
            anonymousMode = true
        )
        assertEquals(ConnectionErrorKind.AUTH_FAILED, mappedDenied.kind)
        assertEquals(
            "Akses ke share ditolak, cek izin user atau guest di server",
            mappedDenied.message
        )
    }

    @Test
    fun mapSmbConnectFailureMapsOtherSmbApiStatusWithStatusName() {
        val other = smbApiError(
            NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
            SMB2MessageCommandCode.SMB2_TREE_CONNECT
        )
        val mapped = mapSmbConnectFailure(
            other,
            SmbConnectStage.CONNECT_SHARE,
            anonymousMode = false
        )

        assertEquals(ConnectionErrorKind.UNKNOWN, mapped.kind)
        assertEquals(
            "Server SMB menolak permintaan (STATUS_OBJECT_NAME_NOT_FOUND)",
            mapped.message
        )
        assertSame(other, mapped.cause)
    }

    @Test
    fun mapSmbConnectFailureMapsAnonymousNpeAndIllegalStateOnAuthenticate() {
        val npe = NullPointerException("derivationKey is null")
        val mappedNpe = mapSmbConnectFailure(npe, SmbConnectStage.AUTHENTICATE, anonymousMode = true)
        assertEquals(ConnectionErrorKind.AUTH_FAILED, mappedNpe.kind)
        assertEquals(
            "Server menolak akses tanpa login (anonymous/guest), coba isi username dan password",
            mappedNpe.message
        )
        assertSame(npe, mappedNpe.cause)

        val ise = IllegalStateException("session key missing")
        val mappedIse = mapSmbConnectFailure(ise, SmbConnectStage.AUTHENTICATE, anonymousMode = true)
        assertEquals(ConnectionErrorKind.AUTH_FAILED, mappedIse.kind)
        assertEquals(
            "Server menolak akses tanpa login (anonymous/guest), coba isi username dan password",
            mappedIse.message
        )
        assertSame(ise, mappedIse.cause)

        // Non-anonymous NPE tetap dipetakan sebagai UNKNOWN
        val nonAnonNpe = mapSmbConnectFailure(npe, SmbConnectStage.AUTHENTICATE, anonymousMode = false)
        assertEquals(ConnectionErrorKind.UNKNOWN, nonAnonNpe.kind)
        assertEquals(VfsConnectionException.defaultMessage(ConnectionErrorKind.UNKNOWN), nonAnonNpe.message)
    }

    @Test
    fun mapSmbConnectFailureMapsUnreachableAndUnknown() {
        val unreachableErrors = listOf<Throwable>(
            ConnectException("Connection refused"),
            UnknownHostException("no-such-host"),
            SocketException("Network unreachable")
        )
        for (err in unreachableErrors) {
            val mapped = mapSmbConnectFailure(err, SmbConnectStage.CONNECT, anonymousMode = false)
            assertEquals(ConnectionErrorKind.UNREACHABLE, mapped.kind)
            assertEquals(
                VfsConnectionException.defaultMessage(ConnectionErrorKind.UNREACHABLE),
                mapped.message
            )
        }

        val generic = RuntimeException("unexpected")
        val mappedGeneric = mapSmbConnectFailure(generic, SmbConnectStage.CONNECT, anonymousMode = false)
        assertEquals(ConnectionErrorKind.UNKNOWN, mappedGeneric.kind)
        assertEquals(
            VfsConnectionException.defaultMessage(ConnectionErrorKind.UNKNOWN),
            mappedGeneric.message
        )
    }

    @Test
    fun mapSmbConnectFailureNeverLeaksSecretInMessage() {
        val secret = "pw-dummy"
        val sources = listOf<Throwable>(
            smbApiError(NtStatus.STATUS_LOGON_FAILURE, message = "auth failed for $secret"),
            smbApiError(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, message = "secret=$secret"),
            NullPointerException("gagal dengan $secret"),
            SocketTimeoutException("timeout $secret"),
            ConnectException("refused $secret"),
            RuntimeException("boom $secret")
        )

        for (source in sources) {
            val mapped = mapSmbConnectFailure(source, SmbConnectStage.AUTHENTICATE, anonymousMode = false)
            assertFalse(
                "Pesan tidak boleh memuat secret untuk ${source.javaClass.simpleName}: ${mapped.message}",
                mapped.message.orEmpty().contains(secret)
            )
            assertSame(source, mapped.cause)
        }
    }
}
