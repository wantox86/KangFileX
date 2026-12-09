package com.wantox86.kangfilex.data.sftp

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.SftpException
import com.wantox86.kangfilex.data.ssh.HostKeyFailure
import com.wantox86.kangfilex.domain.transfer.TransferFailureMessages
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.FileAlreadyExistsException

class SftpErrorsTest {

    private fun map(e: Throwable, hk: HostKeyFailure? = null, key: Boolean = false) =
        SftpErrors.mapConnectFailure(e, hk, key)

    @Test
    fun hostKeyFailuresWinOverGenericJschException() {
        val jsch = JSchException("reject HostKey: h")
        assertEquals(ConnectionErrorKind.HOST_KEY_REJECTED, map(jsch, HostKeyFailure.REJECTED_NEW).kind)
        assertEquals(ConnectionErrorKind.HOST_KEY_CHANGED, map(jsch, HostKeyFailure.REJECTED_CHANGED).kind)
        assertEquals(ConnectionErrorKind.HOST_KEY_UNVERIFIED, map(jsch, HostKeyFailure.UNVERIFIED).kind)
        assertEquals(ConnectionErrorKind.HOST_KEY_REJECTED, map(jsch, HostKeyFailure.WEAK_KEY).kind)
        assertTrue(map(jsch, HostKeyFailure.WEAK_KEY).message.orEmpty().contains("tidak aman"))
    }

    @Test
    fun hostKeyChangedMessageWarnsAboutMitm() {
        val msg = map(JSchException("x"), HostKeyFailure.REJECTED_CHANGED).message.orEmpty()
        assertTrue(msg.contains("BERUBAH"))
        assertTrue(msg.contains("MITM"))
    }

    @Test
    fun unreachableTimeoutAndAuth() {
        assertEquals(
            ConnectionErrorKind.UNREACHABLE,
            map(JSchException("java.net.UnknownHostException: x", UnknownHostException("x"))).kind
        )
        assertEquals(
            ConnectionErrorKind.UNREACHABLE,
            map(JSchException("java.net.ConnectException: Connection refused", ConnectException("refused"))).kind
        )
        assertEquals(
            ConnectionErrorKind.UNREACHABLE,
            map(JSchException("x", NoRouteToHostException("n"))).kind
        )
        assertEquals(ConnectionErrorKind.TIMEOUT, map(JSchException("timeout: socket is not established")).kind)
        assertEquals(
            ConnectionErrorKind.TIMEOUT,
            map(JSchException("x", SocketTimeoutException("Read timed out"))).kind
        )
        assertEquals(ConnectionErrorKind.AUTH_FAILED, map(JSchException("Auth fail")).kind)
        assertEquals(ConnectionErrorKind.AUTH_FAILED, map(JSchException("Auth cancel for methods 'publickey'")).kind)
    }

    @Test
    fun authMessageDiffersByMethodAndNeverEchoesRawJschText() {
        val pw = map(JSchException("Auth fail for user rahasia"), key = false)
        val key = map(JSchException("Auth fail"), key = true)
        assertTrue(pw.message.orEmpty().contains("password"))
        assertTrue(key.message.orEmpty().contains("key"))
        assertFalse(pw.message.orEmpty().contains("rahasia"))
    }

    @Test
    fun algorithmNegotiationFailureIsExplainedAndConfigInvalid() {
        val e = map(JSchException("Algorithm negotiation fail: algorithmName=\"server_host_key\" ..."))
        assertEquals(ConnectionErrorKind.CONFIG_INVALID, e.kind)
        assertTrue(e.message.orEmpty().contains("algoritma"))
    }

    @Test
    fun unknownErrorFallsBackToGenericMessage() {
        val e = map(RuntimeException("misterius"))
        assertEquals(ConnectionErrorKind.UNKNOWN, e.kind)
        assertEquals(VfsConnectionException.defaultMessage(ConnectionErrorKind.UNKNOWN), e.message)
    }

    @Test
    fun existingConnectionExceptionPassesThrough() {
        val original = VfsConnectionException(ConnectionErrorKind.CONFIG_INVALID, "x")
        assertEquals(original, map(original))
    }

    @Test
    fun operationNoSuchFileIsFileNotFound() {
        val e = SftpErrors.mapOperation(SftpException(ChannelSftp.SSH_FX_NO_SUCH_FILE, "No such file"), "/a/b.txt")
        assertTrue(e is FileNotFoundException)
        assertTrue(e.message.orEmpty().contains("/a/b.txt"))
    }

    @Test
    fun operationPermissionDeniedMatchesTransferMessagePattern() {
        val e = SftpErrors.mapOperation(SftpException(ChannelSftp.SSH_FX_PERMISSION_DENIED, "Permission denied"), "/root/x.txt")
        assertEquals("Izin akses ditolak: x.txt", TransferFailureMessages.describe(e, "x.txt"))
    }

    @Test
    fun operationNoSpaceMatchesTransferMessagePattern() {
        val e = SftpErrors.mapOperation(SftpException(ChannelSftp.SSH_FX_FAILURE, "No space left on device"), "/d/big.iso")
        assertEquals("Ruang penyimpanan penuh", TransferFailureMessages.describe(e, "big.iso"))
    }

    @Test
    fun operationAlreadyExistsAndNotEmpty() {
        assertTrue(
            SftpErrors.mapOperation(SftpException(ChannelSftp.SSH_FX_FAILURE, "File exists"), "/a") is FileAlreadyExistsException
        )
        assertTrue(
            SftpErrors.mapOperation(SftpException(ChannelSftp.SSH_FX_FAILURE, "Directory not empty"), "/a")
                .message.orEmpty().contains("tidak kosong")
        )
    }

    @Test
    fun connectionLostIsSocketExceptionSoProviderReconnects() {
        val lost = SftpErrors.mapOperation(SftpException(ChannelSftp.SSH_FX_CONNECTION_LOST, "lost"), "/a")
        assertTrue(lost is SocketException)
        assertTrue(SftpErrors.isConnectionDrop(lost))

        val wrapped = SftpErrors.mapOperation(
            SftpException(ChannelSftp.SSH_FX_FAILURE, "Failure", IOException("Pipe closed")), "/a"
        )
        assertTrue(wrapped is SocketException)
        assertTrue(SftpErrors.mapOperation(JSchException("session is down"), "/a") is SocketException)
        assertEquals("Server terputus; transfer dibatalkan", TransferFailureMessages.describe(lost))
    }

    @Test
    fun dropClassificationIgnoresNotFoundAndExists() {
        assertFalse(SftpErrors.isConnectionDrop(FileNotFoundException("x")))
        assertFalse(SftpErrors.isConnectionDrop(FileAlreadyExistsException("x")))
        assertFalse(SftpErrors.isConnectionDrop(IOException("izin")))
        assertTrue(SftpErrors.isConnectionDrop(java.io.EOFException()))
    }

    @Test
    fun hostKeyKindsDescribedByTransferFailureMessages() {
        val e = VfsConnectionException(ConnectionErrorKind.HOST_KEY_CHANGED)
        assertTrue(TransferFailureMessages.describe(e).contains("BERUBAH"))
        val u = VfsConnectionException(ConnectionErrorKind.HOST_KEY_UNVERIFIED)
        assertTrue(TransferFailureMessages.describe(u).contains("belum dipercaya"))
    }

    @Test
    fun connectionDroppedRightAfterTrustGivesRetryHint() {
        val e = SftpErrors.mapConnectFailure(JSchException("Connection reset"), null, false, hostJustTrusted = true)
        assertEquals(SftpErrors.HOST_TRUSTED_RETRY_MESSAGE, e.message)
        assertTrue(e.message.orEmpty().contains("coba hubungkan lagi"))
        // Tanpa trust barusan, pesan generik; auth failed tak ditimpa.
        assertEquals(
            VfsConnectionException.defaultMessage(ConnectionErrorKind.UNKNOWN),
            SftpErrors.mapConnectFailure(JSchException("Connection reset"), null, false).message
        )
        assertEquals(
            ConnectionErrorKind.AUTH_FAILED,
            SftpErrors.mapConnectFailure(JSchException("Auth fail"), null, false, hostJustTrusted = true).kind
        )
    }

    @Test
    fun trustedRetryHintOnlyForServerClosedPatternsNotRealTimeouts() {
        for (msg in listOf("Connection closed by server", "End of IO Stream Read", "Connection reset", "Broken pipe")) {
            assertEquals(msg, SftpErrors.HOST_TRUSTED_RETRY_MESSAGE,
                SftpErrors.mapConnectFailure(JSchException(msg), null, false, hostJustTrusted = true).message)
        }
        val timeout = SftpErrors.mapConnectFailure(
            JSchException("timeout: socket is not established", java.net.SocketTimeoutException("connect timed out")),
            null, false, hostJustTrusted = true
        )
        assertEquals(ConnectionErrorKind.TIMEOUT, timeout.kind)
        assertEquals(VfsConnectionException.defaultMessage(ConnectionErrorKind.TIMEOUT), timeout.message)
        val unknown = SftpErrors.mapConnectFailure(JSchException("something odd"), null, false, hostJustTrusted = true)
        assertEquals(VfsConnectionException.defaultMessage(ConnectionErrorKind.UNKNOWN), unknown.message)
    }
}
