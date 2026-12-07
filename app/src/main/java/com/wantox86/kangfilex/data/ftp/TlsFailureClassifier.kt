package com.wantox86.kangfilex.data.ftp

import java.io.IOException
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.PKIXReason
import javax.net.ssl.SSLException
import javax.net.ssl.SSLProtocolException

internal enum class TlsFailureKind {
    UNTRUSTED,
    EXPIRED,
    PROTOCOL,
    OTHER
}

/**
 * Mengklasifikasikan penyebab kegagalan TLS dari rantai [Throwable] yang sudah dikumpulkan
 * (kedalaman terbatas) agar UI dapat menampilkan pesan yang lebih spesifik untuk sertifikat
 * kadaluarsa/belum berlaku ([TlsFailureKind.EXPIRED]), sertifikat tidak dipercaya
 * ([TlsFailureKind.UNTRUSTED]), dan ketidakcocokan protokol/port TLS ([TlsFailureKind.PROTOCOL]).
 *
 * Kontrak dan urutan prioritas pemetaan pesan di `CommonsNetFtpConnection.mapConnectException`:
 * 1. Terlalu banyak koneksi (`isTooManyConnectionsCause`) dicek lebih dulu.
 * 2. **Hostname mismatch menang atas klasifikasi ini**: `isHostnameMismatchCause` dicek SEBELUM
 *    [classify] dipanggil. Kelas ini sengaja TIDAK mengenali hostname mismatch; sertifikat
 *    yang tidak cocok dengan host selalu berujung pesan hostname, walau rantai juga memuat
 *    penyebab EXPIRED/UNTRUSTED/PROTOCOL.
 * 3. Baru setelah itu [classify] dipakai (hasil [TlsFailureKind.OTHER] jatuh ke pemetaan generik
 *    TLS/timeout/unreachable).
 *
 * Prioritas klasifikasi di dalam [classify]:
 * 1. [TlsFailureKind.EXPIRED] diperiksa lebih dulu atas seluruh rantai, berbasis tipe exception
 *    terlebih dahulu lalu pola pesan spesifik pada exception TLS/sertifikat.
 * 2. [TlsFailureKind.UNTRUSTED] diperiksa berikutnya, berbasis tipe exception terlebih dahulu
 *    lalu pola pesan spesifik pada exception TLS/sertifikat.
 * 3. [TlsFailureKind.PROTOCOL] diperiksa berikutnya bila rantai memuat minimal satu [SSLException],
 *    TIDAK memuat [CertificateException]/[CertPathValidatorException]/[CertPathBuilderException],
 *    dan cocok dengan [SSLProtocolException], pola pesan protokol/port TLS pada [IOException],
 *    atau [SSLException] non-subkelas dengan awalan kode balasan FTP 4xx/5xx (mis. AUTH TLS ditolak).
 * 4. Selain itu dikembalikan [TlsFailureKind.OTHER] (termasuk `CertPathValidatorException`
 *    dengan alasan lain seperti `REVOKED`, `INVALID_SIGNATURE`, atau `UNSPECIFIED` tanpa pola
 *    pesan yang cocok, `SSLHandshakeException` generik tanpa pola protokol, serta exception
 *    non-TLS seperti `IOException` atau `SocketException` tanpa [SSLException] di rantai).
 *
 * Sumber dan status verifikasi tiap pola:
 * - **Fakta terverifikasi di JDK 21 (diuji langsung)**:
 *   - `X509Certificate.checkValidity()` melempar [CertificateExpiredException] dengan pesan
 *     `NotAfter: <tanggal>` dan [CertificateNotYetValidException] dengan pesan
 *     `NotBefore: <tanggal>`.
 *   - `CertPathValidator` PKIX melempar [CertPathValidatorException] dengan pesan
 *     `validity check failed`, cause bertipe [CertificateExpiredException] /
 *     [CertificateNotYetValidException], dan `reason` berupa
 *     [CertPathValidatorException.BasicReason.EXPIRED] atau
 *     [CertPathValidatorException.BasicReason.NOT_YET_VALID].
 *   - `TrustManager` PKIX saat trust anchor tidak cocok melempar
 *     `sun.security.validator.ValidatorException` (subkelas [CertificateException]) dengan pesan
 *     `PKIX path building failed: sun.security.provider.certpath.SunCertPathBuilderException: unable to find valid certification path to requested target`
 *     dan cause bertipe [CertPathBuilderException].
 *   - `commons-net` `FTPSClient` melempar [SSLException] langsung (bukan subkelas) dengan
 *     `replyString` (mis. `530 ...` atau `534 ...`) saat perintah `AUTH TLS` ditolak server.
 * - **Terverifikasi dari probe Android (QA-H)**:
 *   - [SSLException] dengan pesan `Unable to parse TLS packet header` saat FTPS implicit
 *     menghubungi port non-TLS (dipetakan ke [TlsFailureKind.PROTOCOL]).
 * - **Belum terverifikasi di Android (menunggu QA emulator)**:
 *   - Pesan persis Conscrypt/Android lain untuk sertifikat maupun kegagalan protokol/port TLS
 *     belum seluruhnya dikonfirmasi langsung di perangkat.
 *   - Pola `Trust anchor for certification path not found` (dikenal dari
 *     [CertPathValidatorException] pada Conscrypt `TrustManagerImpl` dengan reason
 *     [PKIXReason.NO_TRUST_ANCHOR]), `certificate expired`, dan pola pesan ketidakcocokan
 *     protokol/record TLS lainnya bersifat dugaan yang belum dikonfirmasi di perangkat; karena itu
 *     pemetaan utama tetap berbasis tipe exception.
 */
internal object TlsFailureClassifier {

    private val EXPIRED_MESSAGE_REGEX = Regex(
        pattern = """\bNotAfter\b|\bNotBefore\b|certificate\s+(has\s+)?expired|\bnot\s+yet\s+valid\b""",
        option = RegexOption.IGNORE_CASE
    )

    private val FTP_ERROR_REPLY_PREFIX_REGEX = Regex("""^\s*[45]\d\d\b""")

    /**
     * Pola pesan ketidakcocokan protokol/port TLS pada [IOException] (dicocokkan case-insensitive).
     *
     * Pola `"unable to parse tls packet header"` terbukti dari probe Android (QA-H) pada
     * [SSLException] saat FTPS implicit menghubungi port non-TLS.
     */
    private val PROTOCOL_MISMATCH_PATTERNS = listOf(
        "unsupported or unrecognized ssl message",
        "not an ssl/tls record",
        "unable to parse tls packet header",
        "unexpected end of stream",
        "remote host terminated the handshake",
        "connection reset",
        "wrong version number",
        "unknown protocol",
        "handshake_failure",
        "protocol_version",
        "packet length too long",
        "record overflow"
    )

    fun classify(causes: List<Throwable>): TlsFailureKind {
        if (causes.isEmpty()) return TlsFailureKind.OTHER
        if (causes.any { isExpiredCause(it) }) return TlsFailureKind.EXPIRED
        if (causes.any { isUntrustedCause(it) }) return TlsFailureKind.UNTRUSTED
        if (isProtocolMismatch(causes)) return TlsFailureKind.PROTOCOL
        return TlsFailureKind.OTHER
    }

    private fun isProtocolMismatch(causes: List<Throwable>): Boolean {
        if (causes.none { it is SSLException }) return false
        if (
            causes.any {
                it is CertificateException ||
                    it is CertPathValidatorException ||
                    it is CertPathBuilderException
            }
        ) {
            return false
        }
        if (causes.any { it is SSLProtocolException }) return true
        return causes.any { t ->
            val message = t.message ?: return@any false
            if (t is IOException && PROTOCOL_MISMATCH_PATTERNS.any { message.contains(it, ignoreCase = true) }) {
                return@any true
            }
            t.javaClass == SSLException::class.java && FTP_ERROR_REPLY_PREFIX_REGEX.containsMatchIn(message)
        }
    }

    private fun isExpiredCause(t: Throwable): Boolean {
        if (t is CertificateExpiredException || t is CertificateNotYetValidException) {
            return true
        }
        if (
            t is CertPathValidatorException &&
            (
                t.reason == CertPathValidatorException.BasicReason.EXPIRED ||
                    t.reason == CertPathValidatorException.BasicReason.NOT_YET_VALID
                )
        ) {
            return true
        }
        if (t is CertificateException || t is SSLException || t is CertPathValidatorException) {
            val message = t.message ?: return false
            return EXPIRED_MESSAGE_REGEX.containsMatchIn(message)
        }
        return false
    }

    private fun isUntrustedCause(t: Throwable): Boolean {
        if (t is CertPathBuilderException) {
            return true
        }
        if (t is CertPathValidatorException && t.reason == PKIXReason.NO_TRUST_ANCHOR) {
            return true
        }
        if (
            t is CertificateException ||
            t is SSLException ||
            t is CertPathValidatorException ||
            t is CertPathBuilderException
        ) {
            val message = t.message ?: return false
            return message.contains("PKIX path building failed", ignoreCase = true) ||
                message.contains("unable to find valid certification path", ignoreCase = true) ||
                message.contains("Trust anchor for certification path not found", ignoreCase = true)
        }
        return false
    }
}

/**
 * DIAGNOSIS: boleh dihapus setelah pemetaan Android stabil; dilacak di tiket Planka KF-25.
 *
 * Meringkas urutan nama kelas exception pada rantai kegagalan TLS
 * (kedalaman maks 8) agar QA berikutnya dapat membaca kelas exception Android yang sebenarnya
 * dan memperluas pemetaan (mis. hostname mismatch atau IP tanpa SAN).
 *
 * Sengaja hanya memuat nama kelas lengkap (`javaClass.name`) dan tidak memuat pesan exception,
 * host, port, kredensial, ataupun isi sertifikat.
 */
internal fun tlsFailureChainSummary(causes: List<Throwable>): String {
    return "TLS failure chain: " + causes.take(8).joinToString(" <- ") { it.javaClass.name }
}
