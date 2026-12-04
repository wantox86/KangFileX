package com.wantox86.kangfilex.data.net

import java.net.IDN

/**
 * Utilitas konversi nama host Unicode (IDN) ke bentuk ASCII/ACE (punycode `xn--...`)
 * tanpa melakukan lookup DNS.
 */
internal object HostNames {

    private const val MAX_HOST_LENGTH = 253
    private const val MAX_LABEL_LENGTH = 63

    /**
     * Mengubah [host] menjadi bentuk ASCII/ACE yang siap dipakai untuk koneksi jaringan
     * dan pencocokan SAN sertifikat TLS, atau `null` bila tidak valid.
     *
     * Host ASCII murni (termasuk literal IPv4, IPv6, dan `[IPv6]`) dikembalikan apa adanya
     * setelah `trim` selama memenuhi batas panjang dan tidak memuat karakter terlarang.
     * Konversi IDN menggunakan flag `0` (tanpa [IDN.ALLOW_UNASSIGNED]) sehingga host yang
     * mengandung code point Unicode tak-ter-assign ditolak (`null`) demi validasi lebih ketat/aman.
     *
     * Validasi sengaja LONGGAR untuk karakter nama host non-terlarang: `_`, `!`, dan label
     * berawalan `-` tidak ditolak karena nama NetBIOS/Docker dengan `_` sah dipakai di LAN.
     * Fungsi ini murni dan murah (O(n); IDN hanya dipanggil untuk host non-ASCII) sehingga
     * aman dipanggil per ketikan dari form.
     */
    fun toAscii(host: String): String? {
        val trimmed = host.trim()
        if (trimmed.isEmpty()) return null
        if (hasForbiddenChar(trimmed)) return null

        val ascii = if (isPureAscii(trimmed)) {
            trimmed
        } else {
            try {
                IDN.toASCII(trimmed, 0)
            } catch (_: IllegalArgumentException) {
                return null
            } catch (_: RuntimeException) {
                return null
            }
        }

        if (ascii.isEmpty() || ascii.length > MAX_HOST_LENGTH) return null
        if (hasForbiddenChar(ascii)) return null
        if (ascii.split('.').any { it.length > MAX_LABEL_LENGTH }) return null
        return ascii
    }

    fun isValid(host: String): Boolean = toAscii(host) != null

    private fun isPureAscii(value: String): Boolean = value.all { it.code < 0x80 }

    private fun hasForbiddenChar(value: String): Boolean = value.any { ch ->
        ch == '\u0000' ||
            ch == '/' ||
            ch == '@' ||
            ch.isWhitespace() ||
            ch.isISOControl()
    }
}
