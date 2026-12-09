package com.wantox86.kangfilex.data.sftp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SftpSecretTest {

    private val pem = "-----BEGIN OPENSSH PRIVATE KEY-----\nAAAA\n-----END OPENSSH PRIVATE KEY-----\n".toByteArray()

    @Test
    fun keyRoundTripWithAndWithoutPassphrase() {
        val withPass = SftpSecret.encodeKey(pem, "pass frase ☃")
        val m1 = SftpSecret.decodeKey(withPass)!!
        assertArrayEquals(pem, m1.privateKey)
        assertEquals("pass frase ☃", String(m1.passphrase!!, Charsets.UTF_8))

        val noPass = SftpSecret.decodeKey(SftpSecret.encodeKey(pem, null))!!
        assertArrayEquals(pem, noPass.privateKey)
        assertNull(noPass.passphrase)
        assertNull(SftpSecret.decodeKey(SftpSecret.encodeKey(pem, ""))!!.passphrase)
    }

    @Test
    fun plainPasswordIsNotMistakenForKeySecret() {
        assertFalse(SftpSecret.isKeySecret("hunter2"))
        assertNull(SftpSecret.decodeKey("hunter2"))
        assertNull(SftpSecret.decodeKey(null))
        assertFalse(SftpSecret.isKeySecret(null))
    }

    @Test
    fun malformedKeySecretIsRejectedNotCrashing() {
        assertNull(SftpSecret.decodeKey("KFXKEY1\nonlyone"))
        assertNull(SftpSecret.decodeKey("KFXKEY1\n!!!\n!!!"))
    }

    @Test
    fun keyMaterialToStringDoesNotLeak() {
        val m = SftpSecret.decodeKey(SftpSecret.encodeKey(pem, "rahasia"))!!
        assertFalse(m.toString().contains("rahasia"))
        assertFalse(m.toString().contains("BEGIN"))
    }

    @Test
    fun checkKeyFileAcceptsPemAndOpenSsh() {
        assertEquals(SftpSecret.KeyCheck.Ok, SftpSecret.checkKeyFile(pem, truncated = false))
        val rsa = "-----BEGIN RSA PRIVATE KEY-----\nx\n-----END RSA PRIVATE KEY-----".toByteArray()
        assertEquals(SftpSecret.KeyCheck.Ok, SftpSecret.checkKeyFile(rsa, false))
        val withBom = "\n  -----BEGIN EC PRIVATE KEY-----\n".toByteArray()
        assertEquals(SftpSecret.KeyCheck.Ok, SftpSecret.checkKeyFile(withBom, false))
    }

    @Test
    fun checkKeyFileRejectsWrongFiles() {
        fun msg(b: ByteArray, t: Boolean = false) =
            (SftpSecret.checkKeyFile(b, t) as SftpSecret.KeyCheck.Invalid).message
        assertTrue(msg(ByteArray(0)).contains("kosong"))
        assertTrue(msg(ByteArray(10), t = true).contains("terlalu besar"))
        assertTrue(msg(ByteArray(SftpSecret.MAX_KEY_BYTES + 1) { 65 }).contains("terlalu besar"))
        assertTrue(msg("PuTTY-User-Key-File-3: ssh-ed25519".toByteArray()).contains("PuTTY"))
        assertTrue(msg("hello world".toByteArray()).contains("PEM"))
        assertTrue(msg("-----BEGIN PUBLIC KEY-----\nx".toByteArray()).contains("public"))
    }
}
