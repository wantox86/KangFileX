package com.wantox86.kangfilex.data.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.coroutines.resume

/**
 * [SmbDiscovery] di Android: probe TCP 445 pada subnet WiFi/Ethernet aktif, ditambah nama best effort dari
 * mDNS `_smb._tcp` dan NetBIOS. Hasil scan sengaja tidak pernah ditulis ke log.
 */
class AndroidSmbDiscovery(context: Context) : SmbDiscovery {

    private val appContext = context.applicationContext

    private class Lan(val network: Network, val address: String, val prefixLength: Int)

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun scan(): Flow<SmbScanEvent> = channelFlow {
        val lan = currentLan()
        val hosts = lan?.let { LanSubnet.hostsFor(it.address, it.prefixLength) }.orEmpty()
        if (lan == null || hosts.isEmpty()) {
            send(SmbScanEvent.NoLan)
            return@channelFlow
        }
        send(SmbScanEvent.Progress(0, hosts.size))
        val mdns = launch { collectMdnsNames() }
        val dispatcher = Dispatchers.IO.limitedParallelism(CONCURRENCY)
        val netBios = mutableListOf<Job>()
        var scanned = 0
        probeHosts(
            hosts = hosts,
            concurrency = CONCURRENCY,
            probe = { host -> withContext(dispatcher) { isSmbOpen(lan.network, host) } },
            onProbed = { host, open ->
                if (open) {
                    send(SmbScanEvent.Found(host))
                    netBios += this@channelFlow.launch(Dispatchers.IO) {
                        NetBiosName.query(host, NETBIOS_TIMEOUT_MILLIS) { lan.network.bindSocket(it) }
                            ?.let { send(SmbScanEvent.Named(host, it)) }
                    }
                }
                send(SmbScanEvent.Progress(++scanned, hosts.size))
            }
        )
        netBios.joinAll()
        // Beri mDNS sedikit waktu menyelesaikan resolve sebelum ditutup.
        delay(MDNS_GRACE_MILLIS)
        mdns.cancel()
    }.flowOn(Dispatchers.Default)

    /** Jaringan WiFi/Ethernet (bukan VPN) beserta alamat IPv4-nya; jaringan aktif didahulukan. */
    @Suppress("DEPRECATION")
    private fun currentLan(): Lan? {
        val manager = appContext.getSystemService(ConnectivityManager::class.java) ?: return null
        val candidates = listOfNotNull(manager.activeNetwork) + manager.allNetworks
        return candidates.firstNotNullOfOrNull { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
            val isLan = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (!isLan || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@firstNotNullOfOrNull null
            manager.getLinkProperties(network)?.linkAddresses
                ?.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
                ?.let { link -> link.address.hostAddress?.let { Lan(network, it, link.prefixLength) } }
        }
    }

    private fun isSmbOpen(network: Network, host: String): Boolean = runCatching {
        Socket().use { socket ->
            runCatching { network.bindSocket(socket) }
            socket.connect(InetSocketAddress(host, SMB_PORT), PROBE_TIMEOUT_MILLIS)
        }
    }.isSuccess

    /**
     * Discovery `_smb._tcp` sampai dibatalkan. Resolve dijalankan satu per satu karena NsdManager lama menolak
     * resolve paralel.
     */
    private suspend fun ProducerScope<SmbScanEvent>.collectMdnsNames() {
        val nsd = appContext.getSystemService(NsdManager::class.java) ?: return
        val found = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                found.close()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                found.trySend(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
        }
        if (runCatching { nsd.discoverServices(MDNS_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }.isFailure) return
        try {
            for (service in found) {
                val resolved = withTimeoutOrNull(MDNS_RESOLVE_TIMEOUT_MILLIS) { resolve(nsd, service) } ?: continue
                @Suppress("DEPRECATION")
                val address = (resolved.host as? Inet4Address)?.hostAddress ?: continue
                send(SmbScanEvent.Named(address, resolved.serviceName))
            }
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolve(nsd: NsdManager, service: NsdServiceInfo): NsdServiceInfo? =
        suspendCancellableCoroutine { continuation ->
            val listener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    if (continuation.isActive) continuation.resume(null)
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    if (continuation.isActive) continuation.resume(serviceInfo)
                }
            }
            if (runCatching { nsd.resolveService(service, listener) }.isFailure && continuation.isActive) {
                continuation.resume(null)
            }
        }

    private companion object {
        const val SMB_PORT = 445
        const val CONCURRENCY = 32
        const val PROBE_TIMEOUT_MILLIS = 400
        const val NETBIOS_TIMEOUT_MILLIS = 500
        const val MDNS_TYPE = "_smb._tcp."
        const val MDNS_RESOLVE_TIMEOUT_MILLIS = 2_000L
        const val MDNS_GRACE_MILLIS = 1_500L
    }
}
