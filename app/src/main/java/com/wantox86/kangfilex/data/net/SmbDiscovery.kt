package com.wantox86.kangfilex.data.net

/** Server SMB yang ditemukan di jaringan lokal. [name] best effort, boleh null. */
data class DiscoveredSmbServer(val address: String, val name: String? = null)

sealed interface SmbScanEvent {
    data class Progress(val scanned: Int, val total: Int) : SmbScanEvent
    data class Found(val address: String) : SmbScanEvent
    data class Named(val address: String, val name: String) : SmbScanEvent

    /** Perangkat tidak tersambung ke WiFi/Ethernet dengan alamat IPv4. */
    data object NoLan : SmbScanEvent
}

/** Pencarian server SMB di subnet lokal. Flow selesai saat scan habis; membatalkan collector menghentikannya. */
interface SmbDiscovery {
    fun scan(): kotlinx.coroutines.flow.Flow<SmbScanEvent>
}
