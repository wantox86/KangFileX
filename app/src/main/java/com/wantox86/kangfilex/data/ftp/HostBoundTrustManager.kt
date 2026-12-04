package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.data.net.HostNames
import java.net.InetAddress
import java.net.Socket
import java.security.cert.CertificateException
import java.security.cert.CertificateParsingException
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/**
 * Pencocok hostname sertifikat X.509 murni tanpa API internal JDK (`sun.*`) dan tanpa lookup DNS.
 *
 * Aturan utama:
 * - IP literal (IPv4/IPv6) hanya dicocokkan terhadap SAN bertipe iPAddress (tipe 7), tanpa fallback
 *   ke CN atau SAN dNSName.
 * - Host DNS dicocokkan terhadap SAN dNSName (tipe 2) jika ada; fallback ke CN pertama pada subjek
 *   hanya bila sertifikat tidak memiliki SAN sama sekali (RFC 6125).
 * - Wildcard hanya sah jika tepat satu `*` berdiri sendiri sebagai label paling kiri pada pola
 *   berisi minimal 3 label (mis. `*.example.test`), dan tidak pernah cocok dengan IP literal.
 */
internal object CertHostnameMatcher {

    private const val SAN_TYPE_DNS = 2
    private const val SAN_TYPE_IP = 7
    private val IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    fun matches(host: String, cert: X509Certificate): Boolean {
        if (host.contains('\u0000')) return false
        val raw = host.trim()
        if (raw.isEmpty()) return false

        val unbracketed = if (raw.startsWith("[") && raw.endsWith("]")) {
            val inside = raw.substring(1, raw.length - 1)
            if (!inside.contains(':')) return false
            inside
        } else {
            raw
        }

        val asciiHost = if (unbracketed.any { it.code >= 0x80 }) {
            HostNames.toAscii(unbracketed) ?: return false
        } else {
            unbracketed
        }

        val normalizedHost = stripSingleTrailingDot(asciiHost).lowercase(Locale.ROOT)
        if (normalizedHost.isEmpty()) return false

        val dnsSans = mutableListOf<String>()
        val ipSans = mutableListOf<String>()
        val sans: Collection<List<*>>? = try {
            cert.subjectAlternativeNames
        } catch (_: CertificateParsingException) {
            return false
        }
        sans?.forEach { entry ->
            if (entry.size >= 2) {
                val type = entry[0] as? Int
                val value = entry[1] as? String
                if (value != null && !value.contains('\u0000')) {
                    when (type) {
                        SAN_TYPE_DNS -> dnsSans.add(value)
                        SAN_TYPE_IP -> ipSans.add(value)
                    }
                }
            }
        }

        if (isIpv4Literal(normalizedHost)) {
            return ipSans.any { it.trim() == normalizedHost }
        }

        if (normalizedHost.contains(':')) {
            val hostBytes = parseIpv6Bytes(normalizedHost) ?: return false
            return ipSans.any { san ->
                parseIpv6Bytes(san.trim())?.contentEquals(hostBytes) == true
            }
        }

        if (!sans.isNullOrEmpty()) {
            return dnsSans.any { matchesDnsPattern(normalizedHost, it) }
        }

        val cn = extractFirstCn(cert.subjectX500Principal.getName(X500Principal.RFC2253))
            ?: return false
        if (cn.contains('\u0000')) return false
        return matchesDnsPattern(normalizedHost, cn)
    }

    private fun stripSingleTrailingDot(value: String): String {
        return if (value.endsWith(".")) value.dropLast(1) else value
    }

    private fun isIpv4Literal(value: String): Boolean {
        if (!IPV4_REGEX.matches(value)) return false
        return value.split('.').all { octet ->
            val parsed = octet.toIntOrNull()
            parsed != null && parsed in 0..255
        }
    }

    private fun isIpv6LiteralCandidate(value: String): Boolean {
        if (value.isEmpty() || !value.contains(':') || value.contains('%')) return false
        return value.all { ch ->
            (ch in '0'..'9') || (ch in 'a'..'f') || (ch in 'A'..'F') || ch == ':' || ch == '.'
        }
    }

    private fun parseIpv6Bytes(literal: String): ByteArray? {
        if (!isIpv6LiteralCandidate(literal)) return null
        return try {
            // Aman tanpa DNS lookup karena sudah dipastikan hanya karakter literal IPv6.
            InetAddress.getByName(literal).address
        } catch (_: Exception) {
            null
        }
    }

    private fun matchesDnsPattern(normalizedHost: String, pattern: String): Boolean {
        if (normalizedHost.contains('\u0000') || pattern.contains('\u0000')) return false
        val h = normalizedHost
        val p = stripSingleTrailingDot(pattern.trim()).lowercase(Locale.ROOT)
        if (h.isEmpty() || p.isEmpty()) return false
        if (h.endsWith('.') || p.endsWith('.')) return false
        if (isIpv4Literal(h) || h.contains(':')) return false

        val firstStar = p.indexOf('*')
        if (firstStar < 0) {
            return h == p
        }
        // Hanya boleh ada tepat satu '*'
        if (p.indexOf('*', firstStar + 1) >= 0) return false

        val patternLabels = p.split('.')
        // Minimal 3 label (mis. *.example.test) dan label paling kiri persis "*"
        if (patternLabels.size < 3 || patternLabels[0] != "*") return false
        if (patternLabels.any { it.isEmpty() }) return false

        val hostLabels = h.split('.')
        if (hostLabels.size != patternLabels.size) return false
        if (hostLabels[0].isEmpty()) return false

        for (i in 1 until patternLabels.size) {
            if (hostLabels[i] != patternLabels[i]) return false
        }
        return true
    }

    /**
     * Parser sederhana atas DN berformat RFC 2253 untuk mengambil nilai atribut `CN` pertama
     * (paling spesifik). Menangani escape `\,`, `\+`, `\\`, serta escape heksadesimal `\XX`.
     */
    private fun extractFirstCn(rfc2253Dn: String): String? {
        val rdns = splitUnescaped(rfc2253Dn, ',')
        for (rdn in rdns) {
            val avas = splitUnescaped(rdn, '+')
            for (ava in avas) {
                val eqIndex = ava.indexOf('=')
                if (eqIndex <= 0) continue
                val attrType = ava.substring(0, eqIndex).trim().uppercase(Locale.ROOT)
                if (attrType == "CN" || attrType == "2.5.4.3") {
                    val rawValue = ava.substring(eqIndex + 1).trim()
                    val unquoted = if (rawValue.length >= 2 && rawValue.startsWith("\"") && rawValue.endsWith("\"")) {
                        rawValue.substring(1, rawValue.length - 1)
                    } else {
                        rawValue
                    }
                    return unescapeRfc2253Value(unquoted)
                }
            }
        }
        return null
    }

    private fun splitUnescaped(input: String, delimiter: Char): List<String> {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var escaped = false
        var inQuotes = false
        for (ch in input) {
            if (escaped) {
                current.append(ch)
                escaped = false
            } else if (ch == '\\') {
                current.append(ch)
                escaped = true
            } else if (ch == '"') {
                current.append(ch)
                inQuotes = !inQuotes
            } else if (ch == delimiter && !inQuotes) {
                parts.add(current.toString())
                current.setLength(0)
            } else {
                current.append(ch)
            }
        }
        parts.add(current.toString())
        return parts
    }

    private fun unescapeRfc2253Value(value: String): String {
        val result = StringBuilder(value.length)
        val hexBytes = mutableListOf<Byte>()
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                if (i + 2 < value.length && isHexDigit(value[i + 1]) && isHexDigit(value[i + 2])) {
                    val byteVal = value.substring(i + 1, i + 3).toInt(16).toByte()
                    hexBytes.add(byteVal)
                    i += 3
                    continue
                }
                if (hexBytes.isNotEmpty()) {
                    result.append(String(hexBytes.toByteArray(), Charsets.UTF_8))
                    hexBytes.clear()
                }
                result.append(value[i + 1])
                i += 2
            } else {
                if (hexBytes.isNotEmpty()) {
                    result.append(String(hexBytes.toByteArray(), Charsets.UTF_8))
                    hexBytes.clear()
                }
                result.append(ch)
                i++
            }
        }
        if (hexBytes.isNotEmpty()) {
            result.append(String(hexBytes.toByteArray(), Charsets.UTF_8))
        }
        return result.toString()
    }

    private fun isHexDigit(ch: Char): Boolean {
        return (ch in '0'..'9') || (ch in 'a'..'f') || (ch in 'A'..'F')
    }
}

internal class HostnameMismatchException(message: String) : CertificateException(message)

/**
 * Pembungkus [X509ExtendedTrustManager] yang memverifikasi rantai sertifikat lewat [delegate]
 * terlebih dahulu, lalu mencocokkan sertifikat leaf (`chain[0]`) terhadap [expectedHost].
 *
 * Alasan keberadaan kelas ini: pada `commons-net`, `isEndpointCheckingEnabled = true` hanya
 * diterapkan di kanal kontrol; kanal data dibuat melalui `SSLSocketFactory` tanpa endpoint
 * identification, dengan `peerHost` berasal dari alamat balasan `PASV`. Karena kanal kontrol dan
 * kanal data berbagi `SSLContext` yang sama, trust manager ini mengikat keduanya pada hostname
 * kontrol yang dikonfigurasi pengguna ([expectedHost]).
 *
 * CATATAN RISIKO: server dengan `require_ssl_reuse` (mis. vsftpd) mensyaratkan TLS session reuse
 * antara kanal kontrol dan kanal data. Perilaku session reuse bawaan `commons-net` tidak diubah
 * oleh kelas ini, namun tetap perlu diuji QA terhadap server nyata yang mengaktifkan opsi tersebut.
 */
internal class HostBoundTrustManager(
    private val delegate: X509TrustManager,
    val expectedHost: String
) : X509ExtendedTrustManager() {

    @Throws(CertificateException::class)
    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {
        delegate.checkClientTrusted(chain, authType)
    }

    @Throws(CertificateException::class)
    override fun checkClientTrusted(
        chain: Array<X509Certificate>?,
        authType: String?,
        socket: Socket?
    ) {
        if (delegate is X509ExtendedTrustManager) {
            delegate.checkClientTrusted(chain, authType, socket)
        } else {
            delegate.checkClientTrusted(chain, authType)
        }
    }

    @Throws(CertificateException::class)
    override fun checkClientTrusted(
        chain: Array<X509Certificate>?,
        authType: String?,
        engine: SSLEngine?
    ) {
        if (delegate is X509ExtendedTrustManager) {
            delegate.checkClientTrusted(chain, authType, engine)
        } else {
            delegate.checkClientTrusted(chain, authType)
        }
    }

    @Throws(CertificateException::class)
    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
        requireChain(chain)
        delegate.checkServerTrusted(chain, authType)
        verifyHost(chain)
    }

    @Throws(CertificateException::class)
    override fun checkServerTrusted(
        chain: Array<X509Certificate>?,
        authType: String?,
        socket: Socket?
    ) {
        requireChain(chain)
        if (delegate is X509ExtendedTrustManager) {
            delegate.checkServerTrusted(chain, authType, socket)
        } else {
            delegate.checkServerTrusted(chain, authType)
        }
        verifyHost(chain)
    }

    @Throws(CertificateException::class)
    override fun checkServerTrusted(
        chain: Array<X509Certificate>?,
        authType: String?,
        engine: SSLEngine?
    ) {
        requireChain(chain)
        if (delegate is X509ExtendedTrustManager) {
            delegate.checkServerTrusted(chain, authType, engine)
        } else {
            delegate.checkServerTrusted(chain, authType)
        }
        verifyHost(chain)
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = delegate.acceptedIssuers

    @Throws(CertificateException::class)
    private fun requireChain(chain: Array<X509Certificate>?) {
        if (chain.isNullOrEmpty()) {
            throw CertificateException("Rantai sertifikat server kosong")
        }
    }

    @Throws(CertificateException::class)
    private fun verifyHost(chain: Array<X509Certificate>?) {
        val leaf = chain?.firstOrNull()
            ?: throw CertificateException("Rantai sertifikat server kosong")
        if (!CertHostnameMatcher.matches(expectedHost, leaf)) {
            throw HostnameMismatchException("Sertifikat server tidak cocok dengan host '$expectedHost'")
        }
    }
}
