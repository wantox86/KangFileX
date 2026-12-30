package com.wantox86.kangfilex.data.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.share.DiskShare
import com.wantox86.kangfilex.data.net.HostNames
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.thumbnail.RemoteFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/** Timeout lebih pendek dari sesi utama: thumbnail boleh gagal, tidak boleh mengantre lama. */
class SmbjThumbnailConnector(
    /** 0 = tanpa batas idle (streaming: player yang di-pause tidak boleh memutus koneksi). */
    private val soTimeoutSeconds: Long = SO_TIMEOUT_SECONDS
) : SmbThumbnailConnector {

    override fun connect(config: ServerConfig, secret: String?): SmbThumbnailSession {
        var stage = SmbConnectStage.CONNECT
        val client = SMBClient(
            SmbConfig.builder()
                .withTimeout(IO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .withSoTimeout(soTimeoutSeconds, TimeUnit.SECONDS)
                .withMultiProtocolNegotiate(true)
                .withSocketFactory(ConnectTimeoutSocketFactory(CONNECT_TIMEOUT_MS))
                .build()
        )
        try {
            val host = requireNotNull(HostNames.toAscii(config.host.trim()))
            val port = if (config.port > 0) config.port else ProtocolType.SMB.defaultPort
            val connection = client.connect(host, port)
            stage = SmbConnectStage.AUTHENTICATE
            val session = authenticateWithFallback(smbAuthAttempts(config, secret)) { connection.authenticate(it) }
            stage = SmbConnectStage.CONNECT_SHARE
            val shareName = config.shareName?.trim()?.trim('/', '\\').orEmpty()
            val share = session.connectShare(shareName) as DiskShare
            return object : SmbThumbnailSession {
                override val isConnected: Boolean
                    get() = runCatching { connection.isConnected && share.isConnected }.getOrDefault(false)

                override fun open(path: String): RemoteFile = openFile(share, path)

                // Tutup paksa: tanpa logoff yang bisa menunggu server macet.
                override fun close() {
                    runCatching { connection.close(true) }
                    runCatching { client.close() }
                }
            }
        } catch (e: Exception) {
            runCatching { client.close() }
            throw mapSmbConnectFailure(e, stage, anonymousMode = config.anonymous)
        }
    }

    private fun openFile(share: DiskShare, path: String): RemoteFile {
        val file = share.openFile(
            path.trim('/').replace('/', '\\'),
            EnumSet.of(AccessMask.FILE_READ_DATA, AccessMask.FILE_READ_ATTRIBUTES),
            null,
            // Semua share access: tidak menghalangi transfer menulis, me-rename, atau menghapus berkas ini.
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
        )
        return object : RemoteFile {
            override fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int =
                file.read(buffer, fileOffset, offset, length)

            override fun close() {
                file.close()
            }
        }
    }

    private companion object {
        const val IO_TIMEOUT_SECONDS = 10L
        const val SO_TIMEOUT_SECONDS = 30L
        const val CONNECT_TIMEOUT_MS = 8_000
    }
}

private class ConnectTimeoutSocketFactory(private val timeoutMs: Int) : SocketFactory() {
    private fun open(remote: InetSocketAddress, local: InetSocketAddress?): Socket {
        val socket = Socket()
        try {
            if (local != null) socket.bind(local)
            socket.connect(remote, timeoutMs)
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
        return socket
    }

    override fun createSocket(): Socket = Socket()
    override fun createSocket(host: String, port: Int) = open(InetSocketAddress(host, port), null)
    override fun createSocket(host: InetAddress, port: Int) = open(InetSocketAddress(host, port), null)
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int) =
        open(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int) =
        open(InetSocketAddress(address, port), InetSocketAddress(localAddress, localPort))
}
