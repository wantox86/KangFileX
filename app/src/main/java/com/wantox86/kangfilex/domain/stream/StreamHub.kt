package com.wantox86.kangfilex.domain.stream

import java.io.IOException
import java.security.SecureRandom
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Daftar tautan stream (token acak -> berkas di server) dan stream yang sedang terbuka. Semuanya hanya di memori
 * proses: token tidak memuat host, path, atau kredensial, dan hilang saat proses mati.
 */
class StreamHub(
    private val maxStreams: Int = 6,
    private val maxEntries: Int = 8,
    /** Anggaran cache seluruh stream, dalam blok. */
    private val budgetBlocks: Int = ReadAheadReader.MAX_CACHED_BLOCKS * 2,
    val pool: BlockPool = BlockPool(ReadAheadReader.DEFAULT_BLOCK_SIZE),
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val newToken: () -> String = ::randomToken
) {
    class Entry(
        val source: RemoteStreamSource,
        val path: String,
        val name: String,
        val size: Long,
        val mime: String
    )

    data class State(
        val liveStreams: Int,
        val hasTokens: Boolean,
        val idleMs: Long,
        /** Ada fd terbuka yang koneksinya sudah mati. */
        val connectionLost: Boolean
    )

    inner class Stream internal constructor(val entry: Entry) {
        internal val reader = ReadAheadReader(
            size = entry.size,
            open = { entry.source.openStream(entry.path) },
            pool = pool,
            cacheLimit = ::cacheLimit
        )

        val size: Long get() = entry.size

        @Throws(IOException::class)
        fun read(position: Long, buffer: ByteArray, length: Int): Int {
            touch()
            return reader.read(position, buffer, 0, length).also { touch() }
        }

        fun close() = release(this)
    }

    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private val streams = LinkedHashSet<Stream>()
    private val watched = Collections.newSetFromMap(IdentityHashMap<RemoteStreamSource, Boolean>())
    private var lastActivity = nowMs()

    fun register(source: RemoteStreamSource, path: String, name: String, size: Long, mime: String): String {
        val token = newToken()
        val watch = synchronized(this) {
            entries[token] = Entry(source, path, name, size, mime)
            while (entries.size > maxEntries) entries.remove(entries.keys.first())
            touch()
            watched.add(source)
        }
        if (watch) source.addStreamsClosedListener { stop(source) }
        return token
    }

    @Synchronized
    fun entry(token: String): Entry? = entries[token]?.takeIf { !it.source.streamsClosed }

    /** Tidak menyambung ke server (baru pada baca pertama). */
    @Synchronized
    @Throws(IOException::class)
    fun open(token: String): Stream {
        val entry = entry(token) ?: throw IOException("tautan stream sudah tidak berlaku")
        if (streams.count { !it.reader.isDead } >= maxStreams) throw IOException("terlalu banyak stream sekaligus")
        touch()
        return Stream(entry).also { streams.add(it) }
    }

    @Synchronized
    fun revoke(token: String) {
        entries.remove(token)
    }

    /** Server diputus/diubah/dihapus: tautannya dicabut dan fd yang terbuka mulai gagal. */
    fun stop(source: RemoteStreamSource) {
        val closing = synchronized(this) {
            entries.values.removeAll { it.source === source }
            watched.remove(source)
            streams.filter { it.entry.source === source }.also { streams.removeAll(it.toSet()) }
        }
        closing.forEach { it.reader.close() }
        trimPool()
    }

    fun stopAll() {
        val closing = synchronized(this) {
            entries.clear()
            streams.toList().also { streams.clear() }
        }
        closing.forEach { it.reader.close() }
        trimPool()
    }

    @Synchronized
    fun state(): State = State(
        liveStreams = streams.count { !it.reader.isDead },
        hasTokens = entries.isNotEmpty(),
        idleMs = nowMs() - lastActivity,
        connectionLost = streams.any { it.reader.isDead }
    )

    private fun release(stream: Stream) {
        synchronized(this) {
            streams.remove(stream)
            touch()
        }
        stream.reader.close()
        trimPool()
    }

    private fun trimPool() {
        if (synchronized(this) { streams.isEmpty() }) pool.clear()
    }

    @Synchronized
    private fun cacheLimit(): Int =
        (budgetBlocks / maxOf(1, streams.size)).coerceIn(MIN_BLOCKS, ReadAheadReader.MAX_CACHED_BLOCKS)

    @Synchronized
    private fun touch() {
        lastActivity = nowMs()
    }

    private companion object {
        const val MIN_BLOCKS = 8

        fun randomToken(): String {
            val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}

/** Kapan foreground service streaming berhenti. */
object StreamIdlePolicy {
    /** Tidak ada fd, tapi tautan masih berlaku: beri waktu player yang membuka ulang setelah jeda. */
    const val REOPEN_GRACE_MS = 5 * 60_000L

    /** Tidak ada fd dan tidak ada tautan (mis. tidak ada player): berhenti cepat. */
    const val EMPTY_GRACE_MS = 10_000L

    /** Fd masih terbuka tapi tidak pernah dibaca (player dijeda lalu ditinggal). */
    const val PAUSED_LIMIT_MS = 60 * 60_000L

    fun shouldStop(state: StreamHub.State): Boolean = state.idleMs >= when {
        state.liveStreams > 0 -> PAUSED_LIMIT_MS
        state.hasTokens -> REOPEN_GRACE_MS
        else -> EMPTY_GRACE_MS
    }
}
