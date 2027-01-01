package com.wantox86.kangfilex.domain.stream

import com.wantox86.kangfilex.data.smb.SmbThumbnailConnector
import com.wantox86.kangfilex.data.smb.SmbThumbnailSession
import com.wantox86.kangfilex.data.smb.SmbVfsProvider
import com.wantox86.kangfilex.data.local.LocalVfsProvider
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.thumbnail.RemoteFile
import com.wantox86.kangfilex.domain.vfs.VfsProviderRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Alur nyata: registry -> SmbVfsProvider -> pool -> hub, hanya koneksi SMB yang dipalsukan. */
class HubStreamGatewayTest {
    private var connects = 0
    private val connector = SmbThumbnailConnector { _, _ ->
        connects++
        object : SmbThumbnailSession {
            override val isConnected = true
            override fun open(path: String): RemoteFile {
                if (path == "hilang.mp4") throw IOException("tidak ada")
                return object : RemoteFile {
                    override fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int) = length
                    override fun close() = Unit
                }
            }

            override fun close() = Unit
        }
    }
    private val provider = SmbVfsProvider(
        config = ServerConfig(
            id = "s1", label = "NAS", protocol = ProtocolType.SMB, host = "nas", port = 445,
            username = "u", shareName = "share"
        ),
        secret = "rahasia",
        streamConnector = connector
    )
    private val registry = VfsProviderRegistry(LocalVfsProvider()).apply { register(provider) }
    private val hub = StreamHub(pool = BlockPool(64))
    private val gateway = HubStreamGateway(
        hub, registry,
        object : StreamPreference {
            override val alwaysStream: StateFlow<Boolean> = MutableStateFlow(false)
            override fun setAlwaysStream(value: Boolean) = Unit
        }
    ) { token, name -> "content://x.stream/$token/$name" }

    private fun file(name: String, size: Long = 100, providerId: String = "s1") =
        VfsFile(name, "/$name", false, size, 0L, providerId)

    private fun token(uri: String) = uri.split('/')[3]

    @Test
    fun onlyNonEmptyServerVideosCanStream() {
        assertTrue(gateway.canStream(file("a.mp4")))
        assertFalse(gateway.canStream(file("a.jpg")))
        assertFalse(gateway.canStream(file("a.mp4", size = 0)))
        assertFalse(gateway.canStream(file("a.mp4", providerId = "local")))
    }

    @Test
    fun uriCarriesNoHostPathOrCredential() {
        val uri = gateway.prepare(VfsFile("a.mp4", "/private/dir/a.mp4", false, 100, 0L, "s1"), "video/mp4")
        assertTrue(uri.matches(Regex("content://x\\.stream/[0-9a-f]{32}/a\\.mp4")))
    }

    @Test
    fun prepareAndPlayerShareOneLoginAndDisconnectStopsStream() = runTest {
        val uri = gateway.prepare(file("a.mp4"), "video/mp4")
        val streams = (1..4).map { hub.open(token(uri)) }
        streams.forEach { assertEquals(10, it.read(0, ByteArray(10), 10)) }
        assertEquals(1, connects)
        registry.disconnectServer("s1")
        streams.forEach { s -> assertThrows(IOException::class.java) { s.read(0, ByteArray(10), 10) } }
        assertThrows(IOException::class.java) { hub.open(token(uri)) }
        assertThrows(IOException::class.java) { gateway.prepare(file("a.mp4"), "video/mp4") }
    }

    @Test
    fun missingFileFailsPrepareWithoutIssuingToken() {
        assertThrows(IOException::class.java) { gateway.prepare(file("hilang.mp4"), "video/mp4") }
        assertFalse(hub.state().hasTokens)
    }

    @Test
    fun discardRevokesToken() {
        val uri = gateway.prepare(file("a.mp4"), "video/mp4")
        gateway.discard(uri)
        assertThrows(IOException::class.java) { hub.open(token(uri)) }
    }
}
