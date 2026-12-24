package com.wantox86.kangfilex.data.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanSubnetTest {

    @Test
    fun slash24ExcludesNetworkBroadcastAndSelf() {
        val hosts = LanSubnet.hostsFor("192.168.1.20", 24)
        assertEquals(253, hosts.size)
        assertEquals("192.168.1.1", hosts.first())
        assertEquals("192.168.1.254", hosts.last())
        assertFalse("192.168.1.20" in hosts)
        assertFalse("192.168.1.0" in hosts)
        assertFalse("192.168.1.255" in hosts)
    }

    @Test
    fun widerSubnetIsNarrowedToOwnSlash24() {
        val hosts = LanSubnet.hostsFor("10.20.30.40", 8)
        assertEquals(253, hosts.size)
        assertTrue(hosts.all { it.startsWith("10.20.30.") })
    }

    @Test
    fun narrowerSubnetKeepsItsOwnRange() {
        assertEquals(
            listOf("192.168.1.129", "192.168.1.131", "192.168.1.132", "192.168.1.133", "192.168.1.134"),
            LanSubnet.hostsFor("192.168.1.130", 29)
        )
    }

    @Test
    fun highAddressesDoNotOverflow() {
        assertEquals("200.255.255.1", LanSubnet.hostsFor("200.255.255.9", 24).first())
    }

    @Test
    fun invalidOrTooSmallInputGivesNothing() {
        assertTrue(LanSubnet.hostsFor("192.168.1.1", 31).isEmpty())
        assertTrue(LanSubnet.hostsFor("192.168.1.1", 32).isEmpty())
        assertTrue(LanSubnet.hostsFor("192.168.1.1", 0).isEmpty())
        assertTrue(LanSubnet.hostsFor("192.168.1.1", 33).isEmpty())
        assertTrue(LanSubnet.hostsFor("fe80::1", 64).isEmpty())
        assertTrue(LanSubnet.hostsFor("192.168.1.300", 24).isEmpty())
    }
}
