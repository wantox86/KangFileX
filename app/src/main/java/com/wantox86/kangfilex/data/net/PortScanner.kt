package com.wantox86.kangfilex.data.net

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Menjalankan [probe] untuk tiap host dengan paling banyak [concurrency] probe berjalan bersamaan.
 * [onProbed] dipanggil per host begitu probe-nya selesai (hasil bertahap, tidak pernah bersamaan). Membatalkan coroutine pemanggil
 * menghentikan probe yang belum mulai; probe yang sedang berjalan dibatasi timeout-nya sendiri.
 */
internal suspend fun probeHosts(
    hosts: List<String>,
    concurrency: Int,
    probe: suspend (String) -> Boolean,
    onProbed: suspend (host: String, open: Boolean) -> Unit
) = coroutineScope {
    require(concurrency > 0)
    val queue = Channel<String>(Channel.UNLIMITED)
    hosts.forEach { queue.trySend(it) }
    queue.close()
    val report = Mutex()
    repeat(minOf(concurrency, hosts.size)) {
        launch {
            for (host in queue) {
                ensureActive()
                val open = probe(host)
                ensureActive()
                report.withLock { onProbed(host, open) }
            }
        }
    }
}
