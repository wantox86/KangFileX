package com.wantox86.kangfilex.domain.stream

import com.wantox86.kangfilex.domain.thumbnail.RemoteFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class StreamHubTest {
    private class Source : RemoteStreamSource {
        private val listeners = ArrayList<() -> Unit>()
        override var streamsClosed = false
        var down = false
        var opens = 0

        override fun openStream(path: String): RemoteFile {
            if (down) throw IOException("down")
            opens++
            return object : RemoteFile {
                override fun read(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int) = length
                override fun close() = Unit
            }
        }

        override fun addStreamsClosedListener(listener: () -> Unit) {
            listeners.add(listener)
        }

        fun disconnect() {
            streamsClosed = true
            listeners.toList().forEach { it() }
        }
    }

    private var now = 0L
    private val hub = StreamHub(maxStreams = 2, maxEntries = 3, pool = BlockPool(64), nowMs = { now })
    private val source = Source()

    private fun register(s: Source = source, path: String = "/a.mp4") = hub.register(s, path, "a.mp4", 100, "video/mp4")

    private fun StreamHub.Stream.readSome() = read(0, ByteArray(10), 10)

    @Test
    fun tokensAreRandomHexAndUnknownTokenIsRejected() {
        val a = register()
        val b = register()
        assertNotEquals(a, b)
        assertTrue(a.matches(Regex("[0-9a-f]{32}")))
        assertThrows(IOException::class.java) { hub.open("x") }
        hub.revoke(a)
        assertThrows(IOException::class.java) { hub.open(a) }
        assertNotNull(hub.entry(b))
    }

    @Test
    fun oldestTokensAreEvicted() {
        val tokens = (0 until 4).map { register(path = "/$it.mp4") }
        assertNull(hub.entry(tokens[0]))
        assertNotNull(hub.entry(tokens[3]))
    }

    @Test
    fun concurrentStreamsAreLimitedAndSlotIsReturned() {
        val token = register()
        val first = hub.open(token)
        hub.open(token)
        assertThrows(IOException::class.java) { hub.open(token) }
        first.close()
        hub.open(token)
    }

    @Test
    fun disconnectStopsOnlyThatServer() {
        val other = Source()
        val token = register()
        val kept = register(other)
        val stream = hub.open(token)
        val keptStream = hub.open(kept)
        stream.readSome()
        source.disconnect()
        assertThrows(IOException::class.java) { stream.readSome() }
        assertThrows(IOException::class.java) { hub.open(token) }
        assertEquals(10, keptStream.readSome())
        assertEquals(1, hub.state().liveStreams)
    }

    @Test
    fun stopAllRevokesTokensAndFailsOpenStreams() {
        val token = register()
        val stream = hub.open(token)
        hub.stopAll()
        assertThrows(IOException::class.java) { stream.readSome() }
        assertThrows(IOException::class.java) { hub.open(token) }
        assertFalse(hub.state().hasTokens)
        assertEquals(0, hub.state().liveStreams)
    }

    @Test
    fun deadStreamIsNotLiveAndReportsLostConnection() {
        val stream = hub.open(register())
        source.down = true
        assertThrows(IOException::class.java) { stream.readSome() }
        assertEquals(0, hub.state().liveStreams)
        assertTrue(hub.state().connectionLost)
        stream.close()
        assertFalse(hub.state().connectionLost)
    }

    @Test
    fun idlePolicyKeepsGraceForReopeningPlayers() {
        fun stop(live: Int, tokens: Boolean, idle: Long) =
            StreamIdlePolicy.shouldStop(StreamHub.State(live, tokens, idle, false))
        assertFalse(stop(0, true, 4 * 60_000L))
        assertTrue(stop(0, true, 5 * 60_000L))
        assertTrue(stop(0, false, 10_000L))
        assertFalse(stop(1, true, 30 * 60_000L))
        assertTrue(stop(1, true, 60 * 60_000L))
    }

    @Test
    fun readingResetsIdleTime() {
        val stream = hub.open(register())
        now = 50_000
        assertEquals(50_000, hub.state().idleMs)
        stream.readSome()
        assertEquals(0, hub.state().idleMs)
    }
}
