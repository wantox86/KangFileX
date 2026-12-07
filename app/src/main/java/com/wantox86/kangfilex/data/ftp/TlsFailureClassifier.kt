package com.wantox86.kangfilex.data.ftp

import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.PKIXReason
import javax.net.ssl.SSLException

internal enum class TlsFailureKind {
    UNTRUSTED,
    EXPIRED,
    OTHER
}

/**
 * Mengklasifikasikan penyebab kegagalan TLS dari rantai [Throwable] yang sudah dikumpulkan
 * (kedalaman terbatas) agar UI dapat menampilkan pesan yang lebih spesifik untuk sertifikat
 * kadaluarsa/belum berlaku ([TlsFailureKind.EXPIRED]) dan sertifikat tidak dipercaya
 * ([TlsFailureKind.UNTRUSTED]).
 *
 * Kontrak dan urutan prioritas pemetaan pesan di `CommonsNetFtpConnection.mapConnectException`:
 * 1. Terlalu banyak koneksi (`isTooManyConnectionsCause`) dicek lebih dulu.
 * 2. **Hostname mismatch menang atas klasifikasi ini**: `isHostnameMismatchCause` dicek SEBELUM
 *    [classify] dipanggil. Kelas ini sengaja TIDAK mengenali hostname mismatch; sertifikat
 *    yang tidak cocok dengan host selalu berujung pesan hostname, walau rantai juga memuat
 *    penyebab EXPIRED/UNTRUSTED.
 * 3. Baru setelah itu [classify] dipakai (hasil [TlsFailureKind.OTHER] jatuh ke pemetaan generik
 *    TLS/timeout/unreachable).
 *
 * Prioritas klasifikasi di dalam [classify]:
 * 1. [TlsFailureKind.EXPIRED] diperiksa lebih dulu atas seluruh rantai, berbasis tipe exception
 *    terlebih dahulu lalu pola pesan spesifik pada exception TLS/sertifikat.
 * 2. [TlsFailureKind.UNTRUSTED] diperiksa berikutnya, berbasis tipe exception terlebih dahulu
 *    lalu pola pesan spesifik pada exception TLS/sertifikat.
 * 3. Selain itu dikembalikan [TlsFailureKind.OTHER] (termasuk `CertPathValidatorException`
 *    dengan alasan lain seperti `REVOKED`, `INVALID_SIGNATURE`, atau `UNSPECIFIED` tanpa pola
 *    pesan yang cocok, serta exception non-TLS seperti `IOException` atau `SocketException`).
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
 * - **Belum terverifikasi di Android (menunggu QA emulator)**:
 *   - Pesan persis Conscrypt/Android belum dikonfirmasi langsung di perangkat.
 *   - Pola `Trust anchor for certification path not found` (dikenal dari
 *     [CertPathValidatorException] pada Conscrypt `TrustManagerImpl` dengan reason
 *     [PKIXReason.NO_TRUST_ANCHOR]) dan `certificate expired` bersifat dugaan yang belum
 *     dikonfirmasi di perangkat; karena itu pemetaan utama tetap berbasis tipe exception.
 */
internal object TlsFailureClassifier {

    private val EXPIRED_MESSAGE_REGEX = Regex(
        pattern = """\bNotAfter\b|\bNotBefore\b|certificate\s+(has\s+)?expired|\bnot\s+yet\s+valid\b""",
        option = RegexOption.IGNORE_CASE
    )

    fun classify(causes: List<Throwable>): TlsFailureKind {
        if (causes.isEmpty()) return TlsFailureKind.OTHER
        if (causes.any { isExpiredCause(it) }) return TlsFailureKind.EXPIRED
        if (causes.any { isUntrustedCause(it) }) return TlsFailureKind.UNTRUSTED
        return TlsFailureKind.OTHER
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
