package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket

class FtpTooManyConnectionsTest {

    @Test(timeout = 30000)
    fun connectRejectedWith421MapsToUnreachableWithLimitMessage() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            runCatching {
                server.accept().use { socket ->
                    socket.getOutputStream().apply {
                        write("421 Too many connections from your IP\r\n".toByteArray(Charsets.US_ASCII))
                        flush()
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            val config = ServerConfig(
                id = "srv-421",
                label = "Uji 421",
                protocol = ProtocolType.FTP,
                host = "127.0.0.1",
                port = server.localPort,
                anonymous = true
            )

            var caught: VfsConnectionException? = null
            try {
                CommonsNetFtpConnector().open(config, null).close()
            } catch (e: VfsConnectionException) {
                caught = e
            }

            assertNotNull("Seharusnya melempar VfsConnectionException untuk balasan 421", caught)
            assertEquals(ConnectionErrorKind.UNREACHABLE, caught!!.kind)
            assertTrue(
                "Pesan seharusnya memuat 'batas koneksi per IP', tetapi: ${caught.message}",
                caught.message.orEmpty().contains("batas koneksi per IP")
            )
        } finally {
            runCatching { server.close() }
            runCatching { serverThread.join(2000) }
        }
    }

    @Test(timeout = 30000)
    fun loginRejectedWith421MapsToUnreachableWithLimitMessage() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            runCatching {
                server.accept().use { socket ->
                    val out = socket.getOutputStream()
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.US_ASCII))
                    out.write("220 siap\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    // Baca perintah USER lalu balas 421
                    reader.readLine()
                    out.write("421 Too many connections\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            val config = ServerConfig(
                id = "srv-421-login",
                label = "Uji 421 Login",
                protocol = ProtocolType.FTP,
                host = "127.0.0.1",
                port = server.localPort,
                anonymous = true
            )

            var caught: VfsConnectionException? = null
            try {
                CommonsNetFtpConnector().open(config, null).close()
            } catch (e: VfsConnectionException) {
                caught = e
            }

            assertNotNull("Seharusnya melempar VfsConnectionException saat login dibalas 421", caught)
            assertEquals(ConnectionErrorKind.UNREACHABLE, caught!!.kind)
            assertTrue(
                "Pesan seharusnya memuat 'batas koneksi per IP', tetapi: ${caught.message}",
                caught.message.orEmpty().contains("batas koneksi per IP")
            )
        } finally {
            runCatching { server.close() }
            runCatching { serverThread.join(2000) }
        }
    }
}
