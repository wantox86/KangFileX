package com.wantox86.kangfilex.data.net

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PortScannerTest {

    private val hosts = (1..100).map { "h$it" }

    @Test
    fun neverExceedsConcurrencyAndReportsEveryHost() = runTest {
        var running = 0
        var peak = 0
        val open = mutableListOf<String>()
        var reported = 0
        probeHosts(
            hosts = hosts,
            concurrency = 32,
            probe = { host ->
                running++
                peak = maxOf(peak, running)
                delay(400)
                running--
                host.endsWith("0")
            },
            onProbed = { host, isOpen ->
                reported++
                if (isOpen) open += host
            }
        )
        assertEquals(32, peak)
        assertEquals(100, reported)
        assertEquals(10, open.size)
    }

    @Test
    fun resultsArriveIncrementallyAndCancelStopsRemainingProbes() = runTest {
        var started = 0
        var reported = 0
        val job = launch {
            probeHosts(
                hosts = hosts,
                concurrency = 10,
                probe = {
                    started++
                    delay(400)
                    true
                },
                onProbed = { _, _ -> reported++ }
            )
        }
        advanceTimeBy(401)
        assertEquals(10, reported)
        job.cancel()
        advanceUntilIdle()
        assertEquals(10, reported)
        assertEquals(20, started)
    }
}
