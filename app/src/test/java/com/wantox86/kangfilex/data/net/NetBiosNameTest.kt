package com.wantox86.kangfilex.data.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetBiosNameTest {

    private fun entry(name: String, suffix: Int, flags: Int): ByteArray =
        name.padEnd(15).toByteArray(Charsets.US_ASCII) + byteArrayOf(suffix.toByte(), flags.toByte(), 0)

    private fun response(vararg entries: ByteArray): ByteArray {
        val header = byteArrayOf(0, 1, 0x84.toByte(), 0, 0, 0, 0, 1, 0, 0, 0, 0)
        val name = byteArrayOf(32) + "CK".padEnd(32, 'A').toByteArray() + byteArrayOf(0)
        val record = byteArrayOf(0, 0x21, 0, 1, 0, 0, 0, 0, 0, 0, entries.size.toByte())
        return entries.fold(header + name + record) { acc, e -> acc + e }
    }

    @Test
    fun picksUniqueWorkstationName() {
        val data = response(entry("WORKGROUP", 0, 0x80), entry("NAS", 0x20, 0x04), entry("NAS", 0, 0x04))
        assertEquals("NAS", NetBiosName.parseResponse(data))
    }

    @Test
    fun truncatedOrJunkDataGivesNull() {
        val data = response(entry("NAS", 0, 0x04))
        for (length in 0 until data.size) NetBiosName.parseResponse(data, length)
        assertNull(NetBiosName.parseResponse(data, data.size - 5))
        assertNull(NetBiosName.parseResponse(ByteArray(64) { 0x3F }))
        assertNull(NetBiosName.parseResponse(response()))
    }
}
