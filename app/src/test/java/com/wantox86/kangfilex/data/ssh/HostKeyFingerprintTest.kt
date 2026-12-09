package com.wantox86.kangfilex.data.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64

internal fun wireString(bytes: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf((bytes.size ushr 24).toByte(), (bytes.size ushr 16).toByte(), (bytes.size ushr 8).toByte(), bytes.size.toByte()))
    out.write(bytes)
    return out.toByteArray()
}

internal fun blobOf(type: String, vararg fields: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(wireString(type.toByteArray(Charsets.US_ASCII)))
    for (f in fields) out.write(wireString(f))
    return out.toByteArray()
}

/** Blob ed25519 sintetis (32 byte pseudo-acak deterministik dari [seed]). */
internal fun ed25519Blob(seed: Int): ByteArray =
    blobOf("ssh-ed25519", ByteArray(32) { (it * 7 + seed).toByte() })

/** Blob RSA sintetis dengan modulus [bits] bit (bit teratas diset). */
internal fun rsaBlob(bits: Int, seed: Int = 1): ByteArray {
    val n = ByteArray(bits / 8) { (it + seed).toByte() }
    n[0] = (n[0].toInt() or 0x80).toByte()
    // mpint: awalan 0x00 karena bit teratas set
    return blobOf("ssh-rsa", byteArrayOf(1, 0, 1), byteArrayOf(0) + n)
}

class HostKeyFingerprintTest {

    // Kunci publik uji (hanya publik) beserta fingerprint dari `ssh-keygen -lf -E sha256`.
    private val knownPubBase64 = "AAAAC3NzaC1lZDI1NTE5AAAAIHcf5fgNuTG8TsI3+SI+Gz8fzotwVmg4bs1oa36clIC9"
    private val knownFingerprint = "SHA256:LvR7s9sEpf6FHVIPHGKUE9kew2g+HkLKSQt/JKLTS0Q"

    @Test
    fun sha256MatchesOpenSshOutput() {
        val blob = Base64.getDecoder().decode(knownPubBase64)
        assertEquals(knownFingerprint, HostKeyFingerprint.sha256(blob))
    }

    @Test
    fun fingerprintFormatIsSha256PrefixAnd43Base64CharsWithoutPadding() {
        val fp = HostKeyFingerprint.sha256(ed25519Blob(3))
        assertTrue(fp, Regex("^SHA256:[A-Za-z0-9+/]{43}$").matches(fp))
        assertFalse(fp.endsWith("="))
    }

    @Test
    fun matchesIsExactComparison() {
        assertTrue(HostKeyFingerprint.matches(knownFingerprint, knownFingerprint))
        assertFalse(HostKeyFingerprint.matches(knownFingerprint, knownFingerprint.dropLast(1) + "A"))
        assertFalse(HostKeyFingerprint.matches(knownFingerprint, knownFingerprint + "A"))
        assertFalse(HostKeyFingerprint.matches(knownFingerprint, knownFingerprint.lowercase()))
    }

    @Test
    fun keyTypeIsParsedFromBlob() {
        val blob = Base64.getDecoder().decode(knownPubBase64)
        assertEquals("ssh-ed25519", HostKeyFingerprint.keyType(blob))
        assertEquals("ssh-rsa", HostKeyFingerprint.keyType(rsaBlob(2048)))
    }

    @Test
    fun keyTypeIsNullForGarbage() {
        assertNull(HostKeyFingerprint.keyType(ByteArray(0)))
        assertNull(HostKeyFingerprint.keyType(byteArrayOf(0, 0, 0, 99, 1, 2)))
        assertNull(HostKeyFingerprint.keyType(byteArrayOf(0, 0, 0, 0)))
    }

    @Test
    fun rsaBitsCountsModulusBits() {
        assertEquals(2048, HostKeyFingerprint.rsaBits(rsaBlob(2048)))
        assertEquals(1024, HostKeyFingerprint.rsaBits(rsaBlob(1024)))
        assertEquals(4096, HostKeyFingerprint.rsaBits(rsaBlob(4096)))
        assertNull(HostKeyFingerprint.rsaBits(ed25519Blob(1)))
    }

    @Test
    fun allowedTypesExcludeDsaAndSha1Names() {
        assertFalse("ssh-dss" in HostKeyFingerprint.ALLOWED_KEY_TYPES)
        assertTrue("ssh-ed25519" in HostKeyFingerprint.ALLOWED_KEY_TYPES)
    }
}
