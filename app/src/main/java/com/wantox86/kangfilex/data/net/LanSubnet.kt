package com.wantox86.kangfilex.data.net

/** Perhitungan subnet IPv4 untuk scan jaringan lokal. Murni (tanpa API Android). */
internal object LanSubnet {

    /** Cakupan terbesar yang di-scan; subnet yang lebih lebar dipersempit ke /24 berisi alamat perangkat. */
    const val WIDEST_PREFIX = 24

    /**
     * Daftar alamat host yang perlu di-probe untuk perangkat beralamat [address] dengan prefix [prefixLength]:
     * tanpa alamat network, broadcast, dan alamat perangkat sendiri. Kosong bila input tidak valid atau
     * subnet tidak memuat host lain.
     */
    fun hostsFor(address: String, prefixLength: Int): List<String> {
        val own = parse(address) ?: return emptyList()
        if (prefixLength !in 1..32) return emptyList()
        val prefix = maxOf(prefixLength, WIDEST_PREFIX)
        if (prefix >= 31) return emptyList()
        val hostMask = (1 shl (32 - prefix)) - 1
        val network = own and hostMask.inv()
        return (1 until hostMask)
            .map { network or it }
            .filter { it != own }
            .map(::format)
    }

    private fun parse(address: String): Int? {
        val parts = address.split('.')
        if (parts.size != 4) return null
        var value = 0
        for (part in parts) {
            val octet = part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
            value = (value shl 8) or octet
        }
        return value
    }

    private fun format(value: Int): String =
        "${value ushr 24 and 0xFF}.${value ushr 16 and 0xFF}.${value ushr 8 and 0xFF}.${value and 0xFF}"
}
