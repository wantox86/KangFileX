package com.wantox86.kangfilex.presentation.model

import com.wantox86.kangfilex.data.net.DiscoveredSmbServer

/** Status scan jaringan di form SMB; disimpan di ViewModel agar bertahan saat activity di-recreate. */
data class SmbScanState(
    val running: Boolean = false,
    val scanned: Int = 0,
    val total: Int = 0,
    val servers: List<DiscoveredSmbServer> = emptyList(),
    val message: String? = null
)

/** Status pengambilan daftar share. Tidak pernah memuat kredensial. */
data class SmbShareListState(
    val running: Boolean = false,
    val shares: List<String> = emptyList(),
    val message: String? = null
)

const val SMB_SCAN_NO_LAN_MESSAGE =
    "Tidak tersambung ke WiFi/Ethernet. Sambungkan ke jaringan lokal atau isi host secara manual."
const val SMB_SCAN_NO_HOSTS_MESSAGE =
    "Subnet terlalu sempit (mis. /31 atau /32), tidak ada host lain untuk di-scan. Isi host secara manual."
const val SMB_SCAN_BIND_MESSAGE =
    "Scan tidak bisa memakai WiFi/Ethernet (mis. dibatasi VPN). Isi host secara manual."
const val SMB_SCAN_EMPTY_MESSAGE = "Tidak ada server SMB ditemukan. Isi host secara manual."
const val SMB_SCAN_FAILED_MESSAGE = "Scan jaringan gagal. Isi host secara manual."
const val SMB_SHARES_EMPTY_MESSAGE = "Tidak ada share yang terlihat. Ketik nama share secara manual."
const val SMB_SHARES_MANUAL_SUFFIX = "Nama share tetap bisa diketik manual."
const val SMB_SHARES_RETYPE_PASSWORD_MESSAGE =
    "Host/port berubah dari yang tersimpan, ketik ulang password untuk melihat daftar share."

/** Urutan alamat IPv4 numerik (bukan leksikografis). */
fun sortByAddress(servers: List<DiscoveredSmbServer>): List<DiscoveredSmbServer> =
    servers.sortedBy { server ->
        server.address.split('.').fold(0L) { acc, part -> acc * 256 + (part.toLongOrNull() ?: 0L) }
    }
