package com.wantox86.kangfilex.data.net

/** Server SMB yang ditemukan di jaringan lokal. [name] best effort, boleh null. */
data class DiscoveredSmbServer(val address: String, val name: String? = null)

sealed interface SmbScanEvent {
    data class Progress(val scanned: Int, val total: Int) : SmbScanEvent
    data class Found(val address: String) : SmbScanEvent
    data class Named(val address: String, val name: String) : SmbScanEvent

    /** Perangkat tidak tersambung ke WiFi/Ethernet dengan alamat IPv4. */
    data object NoLan : SmbScanEvent

    /** Tersambung, tetapi subnet tidak memuat host lain yang bisa di-scan. */
    data object NoHosts : SmbScanEvent
}

/** Socket tidak bisa diikat ke jaringan LAN; scan dihentikan daripada lewat rute lain. */
class SmbScanBindException(cause: Throwable) : Exception(cause)

/** Alasan scan tidak bisa dimulai untuk alamat LAN [address] (null = tidak ada LAN), atau null bila bisa. */
internal fun scanBlocker(address: String?, prefixLength: Int): SmbScanEvent? = when {
    address == null -> SmbScanEvent.NoLan
    LanSubnet.hostsFor(address, prefixLength).isEmpty() -> SmbScanEvent.NoHosts
    else -> null
}

/** Pencarian server SMB di subnet lokal. Flow selesai saat scan habis; membatalkan collector menghentikannya. */
interface SmbDiscovery {
    fun scan(): kotlinx.coroutines.flow.Flow<SmbScanEvent>
}
