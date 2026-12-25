package com.wantox86.kangfilex.domain.thumbnail

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ThumbnailRepositoryTest {

    private val decoded = mutableListOf<String>()

    private fun request(path: String) = ThumbnailRequest(ThumbnailKey(path, 1L, 1L), MediaKind.IMAGE)

    private fun TestScope.repository(
        maxBytes: Long = 100L,
        maxFailures: Int = 500,
        decode: (String) -> String? = { it },
        dispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler)
    ) = ThumbnailRepository(
        maxBytes = maxBytes,
        sizeOf = { _: String -> 40L },
        prepare = { request ->
            val path = request.key.path
            PreparedDecode(heavy = path.startsWith("big")) { decoded += path; decode(path) }
        },
        maxConcurrent = 1,
        maxFailures = maxFailures,
        dispatcher = dispatcher
    )

    @Test
    fun `video antre satu per satu dan tidak menahan gambar`() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val started = mutableListOf<String>()
        val repo = ThumbnailRepository(
            maxBytes = 1_000L,
            sizeOf = { _: String -> 1L },
            prepare = { request ->
                started += request.key.path
                if (request.kind == MediaKind.VIDEO) gate.await()
                PreparedDecode { request.key.path }
            },
            maxConcurrent = 1,
            dispatcher = StandardTestDispatcher(testScheduler),
            serialVideo = true
        )
        fun video(path: String) = ThumbnailRequest(ThumbnailKey(path, 1L, 1L), MediaKind.VIDEO)
        val first = launch { repo.load(video("v1")) }
        launch { repo.load(video("v2")) }
        launch { repo.load(request("foto")) }
        runCurrent()
        assertEquals(listOf("v1", "foto"), started)
        // Baris video pertama hilang: giliran berikutnya, tanpa meng-cache kegagalan.
        first.cancel()
        runCurrent()
        assertEquals(listOf("v1", "foto", "v2"), started)
        assertNull(repo.peek(video("v1").key))
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(ThumbnailResult.Ready("v2"), repo.peek(video("v2").key))
    }

    @Test
    fun `hasil di-cache, decode sekali`() = runTest {
        val repo = repository()
        assertNull(repo.peek(request("a").key))
        assertEquals(ThumbnailResult.Ready("a"), repo.load(request("a")))
        assertEquals(ThumbnailResult.Ready("a"), repo.load(request("a")))
        assertEquals(listOf("a"), decoded)
    }

    @Test
    fun `permintaan sama yang antre tidak di-decode dua kali`() = runTest {
        val repo = repository()
        repeat(2) { launch { repo.load(request("a")) } }
        advanceUntilIdle()
        assertEquals(listOf("a"), decoded)
    }

    @Test
    fun `kegagalan dan exception di-cache`() = runTest {
        val repo = repository(decode = { if (it == "boom") throw java.io.IOException("rusak") else null })
        repeat(2) {
            assertEquals(ThumbnailResult.Unavailable, repo.load(request("a")))
            assertEquals(ThumbnailResult.Unavailable, repo.load(request("boom")))
        }
        assertEquals(listOf("a", "boom"), decoded)
    }

    @Test
    fun `OutOfMemoryError tidak di-cache`() = runTest {
        val repo = repository(decode = { throw OutOfMemoryError() })
        assertEquals(ThumbnailResult.Unavailable, repo.load(request("a")))
        assertNull(repo.peek(request("a").key))
    }

    @Test
    fun `cache dibatasi byte dan membuang yang paling lama tak dipakai`() = runTest {
        val repo = repository(maxBytes = 100L) // muat 2 entri @40
        repo.load(request("a"))
        repo.load(request("b"))
        repo.peek(request("a").key)
        repo.load(request("c"))
        assertNull(repo.peek(request("b").key))
        assertEquals(ThumbnailResult.Ready("a"), repo.peek(request("a").key))
        assertEquals(ThumbnailResult.Ready("c"), repo.peek(request("c").key))
    }

    @Test
    fun `cache kegagalan juga dibatasi`() = runTest {
        val repo = repository(maxFailures = 2, decode = { null })
        listOf("a", "b", "c").forEach { repo.load(request(it)) }
        assertNull(repo.peek(request("a").key))
        assertEquals(ThumbnailResult.Unavailable, repo.peek(request("c").key))
    }

    @Test
    fun `batal saat masih antre berarti tidak pernah di-decode`() = runTest {
        // Dispatcher manual: decode "a" tertahan sehingga izin semaphore tetap terpakai.
        val held = ArrayDeque<Runnable>()
        var hold = true
        val manual = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (hold) held.add(block) else block.run()
            }
        }
        val repo = repository(dispatcher = manual)
        val first = launch { repo.load(request("a")) }
        val queued = launch { repo.load(request("b")) }
        runCurrent()
        queued.cancel()
        runCurrent()
        hold = false
        held.removeFirst().run()
        advanceUntilIdle()
        first.join()
        assertEquals(listOf("a"), decoded)
        // Izin tidak bocor.
        assertEquals(ThumbnailResult.Ready("c"), repo.load(request("c")))
    }

    @Test
    fun `decode berat antre satu per satu dan berkas kecil tetap dilayani`() = runTest {
        val held = ArrayDeque<Pair<String, Runnable>>()
        val started = mutableListOf<String>()
        var label = ""
        var holdRun = false
        // Menahan coroutine yang baru masuk ke tahap decode berat.
        val manual = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (holdRun) held.add(label to block) else block.run()
            }
        }
        val repo = ThumbnailRepository(
            maxBytes = 1000L,
            sizeOf = { _: String -> 1L },
            prepare = { request ->
                val path = request.key.path
                started += path
                if (path.startsWith("big")) { label = path; holdRun = true }
                PreparedDecode(heavy = path.startsWith("big")) { decoded += path; path }
            },
            maxConcurrent = 2,
            dispatcher = manual
        )
        launch { repo.load(request("big1")) }
        runCurrent()
        assertEquals(1, held.size) // big1 tertahan tepat sebelum decode
        holdRun = false
        launch { repo.load(request("big2")) }
        runCurrent()
        holdRun = false
        launch { repo.load(request("small")) }
        advanceUntilIdle()
        val beforeRelease = decoded.toList()
        // Lepas semua yang tertahan sebelum assert, agar regresi gagal (bukan menggantung).
        holdRun = false
        while (held.isNotEmpty()) {
            held.removeFirst().second.run()
            advanceUntilIdle()
        }
        assertEquals(listOf("small"), beforeRelease) // big2 menunggu big1, small tidak terhalang
        assertEquals(listOf("small", "big1", "big2"), decoded)
    }

    @Test
    fun `clear mengosongkan cache`() = runTest {
        val repo = repository()
        repo.load(request("a"))
        repo.clear()
        assertNull(repo.peek(request("a").key))
    }
}
