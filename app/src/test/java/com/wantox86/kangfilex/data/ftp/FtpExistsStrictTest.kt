package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPCmd
import org.apache.commons.net.ftp.FTPFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.SocketException

/**
 * KF-34: kontrak `existsStrict` FTP yang dipakai TransferEngine untuk memutuskan "tidak ada = lanjut menulis":
 * 550/FileNotFound -> `false` (BUKAN galat), galat jaringan/421 -> exception (fail-closed).
 */
class FtpExistsStrictTest {

    private fun client(
        code: Int = 226,
        text: String = "226 Directory send OK.\r\n",
        files: Array<FTPFile> = emptyArray(),
        throwOnList: Throwable? = null
    ): FTPClient = object : FTPClient() {
        private var replyCode = 200
        private var replyText = "200 OK\r\n"
        override fun isConnected(): Boolean = true
        override fun hasFeature(command: FTPCmd?): Boolean = false
        override fun listFiles(pathname: String?): Array<FTPFile> {
            throwOnList?.let { throw it }
            replyCode = code
            replyText = text
            return files
        }
        override fun getReplyCode(): Int = replyCode
        override fun getReplyString(): String = replyText
    }

    private fun file(name: String, dir: Boolean) = FTPFile().apply {
        this.name = name
        type = if (dir) FTPFile.DIRECTORY_TYPE else FTPFile.FILE_TYPE
        size = 1
    }

    private fun providerOver(c: FTPClient, dispatcher: CoroutineDispatcher): FtpVfsProvider {
        val config = ServerConfig(
            id = "ftp-it", label = "x", protocol = ProtocolType.FTPES, host = "192.168.1.20",
            port = ProtocolType.FTPES.defaultPort, rootPath = "/", username = "u",
            authType = AuthType.PASSWORD, passiveMode = true
        )
        return FtpVfsProvider(config, "pw-uji", FtpConnector { _, _ -> CommonsNetFtpConnection(c) }, ioDispatcher = dispatcher)
    }

    @Test
    fun missingParentDirectory550ReturnsFalseNotError() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val p = providerOver(client(code = 550, text = "550 Failed to open directory.\r\n"), d)
        p.connect()
        assertFalse(p.existsStrict("/tidak-ada/anak.txt"))
    }

    @Test
    fun entryAbsentFromListingReturnsFalseAndPresentReturnsTrue() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val p = providerOver(client(files = arrayOf(file("ada.txt", false))), d)
        p.connect()
        assertTrue(p.existsStrict("/dir/ada.txt"))
        assertFalse(p.existsStrict("/dir/tak-ada.txt"))
        assertTrue(p.existsStrict("/"))
    }

    @Test
    fun socketErrorWhileCheckingThrowsInsteadOfClaimingNotFound() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val p = providerOver(client(throwOnList = SocketException("Connection reset")), d)
        p.connect()
        try {
            p.existsStrict("/dir/x.txt")
            fail("galat jaringan harus jadi exception, bukan false")
        } catch (e: java.io.IOException) {
            // diharapkan (fail-closed)
        }
    }

    @Test
    fun serviceUnavailable421ThrowsUnreachableNotFalse() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val p = providerOver(client(code = 421, text = "421 Service not available\r\n"), d)
        p.connect()
        try {
            p.existsStrict("/dir/x.txt")
            fail("421 harus jadi exception")
        } catch (e: VfsConnectionException) {
            assertEquals(ConnectionErrorKind.UNREACHABLE, e.kind)
        }
    }

    @Test
    fun lenientExistsStillSwallowsNetworkErrorButStrictDoesNot() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val p = providerOver(client(throwOnList = SocketException("Connection reset")), d)
        p.connect()
        assertFalse("exists biasa fail-open (alasan pakai existsStrict di engine)", p.exists("/dir/x.txt"))
    }
}
