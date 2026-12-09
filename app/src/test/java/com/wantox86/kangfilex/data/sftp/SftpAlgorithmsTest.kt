package com.wantox86.kangfilex.data.sftp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SftpAlgorithmsTest {

    @Test
    fun defaultHostKeyOrderHasNoSha1RsaOrDsa() {
        val all = SftpAlgorithms.hostKeyOrder(emptyList()).split(',')
        assertFalse(all.contains("ssh-rsa"))
        assertFalse(all.contains("ssh-dss"))
        assertTrue(all.containsAll(listOf("ssh-ed25519", "rsa-sha2-512", "rsa-sha2-256", "ecdsa-sha2-nistp256")))
        assertEquals(all.size, all.distinct().size)
    }

    @Test
    fun trustedTypeIsPreferredFirst() {
        assertEquals("ecdsa-sha2-nistp256", SftpAlgorithms.hostKeyOrder(listOf("ecdsa-sha2-nistp256")).split(',').first())
        val rsaFirst = SftpAlgorithms.hostKeyOrder(listOf("ssh-rsa")).split(',')
        assertEquals(listOf("rsa-sha2-512", "rsa-sha2-256"), rsaFirst.take(2))
    }

    @Test
    fun unknownTrustedTypeCannotInjectAlgorithms() {
        val order = SftpAlgorithms.hostKeyOrder(listOf("ssh-dss", "evil,ssh-rsa")).split(',')
        assertFalse(order.contains("ssh-dss"))
        assertFalse(order.contains("evil"))
        assertFalse(order.contains("ssh-rsa"))
    }

    @Test
    fun pubkeyAcceptedExcludesSha1() {
        val a = SftpAlgorithms.PUBKEY_ACCEPTED.split(',')
        assertFalse(a.contains("ssh-rsa"))
        assertFalse(a.contains("ssh-dss"))
    }

    @Test
    fun quoteEscapesGlobAndBackslash() {
        assertEquals("/plain/dir", quoteSftpPath("/plain/dir"))
        assertEquals("/a\\[1\\]\\*\\?.txt", quoteSftpPath("/a[1]*?.txt"))
        assertEquals("/back\\\\slash", quoteSftpPath("/back\\slash"))
        assertEquals("/Foto Liburan/日本 ☀.jpg", quoteSftpPath("/Foto Liburan/日本 ☀.jpg"))
    }

    @Test
    fun epochMillisTreatsMtimeAsUnsigned() {
        assertEquals(1_000L, epochMillis(1))
        assertEquals(4_000_000_000_000L, epochMillis(4_000_000_000.toInt()))
    }
}
