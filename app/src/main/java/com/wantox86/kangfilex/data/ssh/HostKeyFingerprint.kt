package com.wantox86.kangfilex.data.ssh

import java.security.MessageDigest
import java.util.Base64

/**
 * Utilitas fingerprint host key SSH. Seluruhnya murni (tanpa Android) agar bisa diuji JVM.
 *
 * Blob host key mengikuti format wire SSH (RFC 4253 6.6): `string keytype` diikuti field spesifik tipe.
 */
object HostKeyFingerprint {

    /** Tipe key yang diizinkan. DSA (`ssh-dss`) dan lainnya ditolak. `ssh-rsa` hanya blob; tanda tangan SHA-2 dipaksa lewat negosiasi. */
    val ALLOWED_KEY_TYPES: Set<String> = setOf(
        "ssh-ed25519",
        "ecdsa-sha2-nistp256",
        "ecdsa-sha2-nistp384",
        "ecdsa-sha2-nistp521",
        "ssh-rsa"
    )

    const val MIN_RSA_BITS = 2048

    /** Fingerprint gaya OpenSSH: `SHA256:` + base64 (tanpa padding) dari SHA-256 blob key. */
    fun sha256(blob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(blob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    /** Perbandingan fingerprint waktu-konstan (terhadap isi). */
    fun matches(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    /** Tipe key dari blob, atau `null` bila blob rusak. */
    fun keyType(blob: ByteArray): String? {
        val reader = WireReader(blob)
        return reader.readString()?.toString(Charsets.US_ASCII)?.takeIf { it.isNotEmpty() && it.length <= 64 }
    }

    /** Jumlah bit modulus RSA dari blob `ssh-rsa`, atau `null` bila bukan RSA/rusak. */
    fun rsaBits(blob: ByteArray): Int? {
        val reader = WireReader(blob)
        val type = reader.readString()?.toString(Charsets.US_ASCII)
        if (type != "ssh-rsa") return null
        reader.readString() ?: return null // eksponen e
        val n = reader.readString() ?: return null
        var start = 0
        while (start < n.size && n[start] == 0.toByte()) start++
        if (start >= n.size) return null
        val first = n[start].toInt() and 0xFF
        val topBits = 32 - Integer.numberOfLeadingZeros(first)
        return (n.size - start - 1) * 8 + topBits
    }

    private class WireReader(private val data: ByteArray) {
        private var pos = 0

        fun readString(): ByteArray? {
            if (pos + 4 > data.size) return null
            val len = ((data[pos].toInt() and 0xFF) shl 24) or
                ((data[pos + 1].toInt() and 0xFF) shl 16) or
                ((data[pos + 2].toInt() and 0xFF) shl 8) or
                (data[pos + 3].toInt() and 0xFF)
            pos += 4
            if (len < 0 || len > data.size - pos) return null
            val out = data.copyOfRange(pos, pos + len)
            pos += len
            return out
        }
    }
}
