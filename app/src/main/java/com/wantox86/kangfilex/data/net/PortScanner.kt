package com.wantox86.kangfilex.data.net

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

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

/**
 * True bila TCP [port] di [host] menerima koneksi. Kegagalan [bind] dilempar sebagai [SmbScanBindException]:
 * probe tidak pernah diam-diam lewat jaringan lain.
 */
internal fun probeTcp(host: String, port: Int, timeoutMillis: Int, bind: (Socket) -> Unit): Boolean =
    Socket().use { socket ->
        try {
            bind(socket)
        } catch (e: Exception) {
            throw SmbScanBindException(e)
        }
        try {
            socket.connect(InetSocketAddress(host, port), timeoutMillis)
            true
        } catch (_: IOException) {
            false
        }
    }
