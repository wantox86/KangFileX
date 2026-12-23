package com.wantox86.kangfilex.data.smb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SrvsvcCodecTest {

    private fun ints(vararg values: Int): ByteArray =
        ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            .apply { values.forEach { putInt(it) } }.array()

    private fun string(value: String): ByteArray {
        val chars = value.length + 1
        val out = ByteArrayOutputStream()
        out.write(ints(chars, 0, chars))
        out.write((value + "\u0000").toByteArray(Charsets.UTF_16LE))
        while (out.size() % 4 != 0) out.write(0)
        return out.toByteArray()
    }

    private fun stub(shares: List<SmbShareInfo>, status: Int = 0): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ints(1, 1, 0x20000, shares.size, 0x20004, shares.size))
        shares.forEach { out.write(ints(1, it.type, 2)) }
        shares.forEach {
            out.write(string(it.name))
            out.write(string("komentar"))
        }
        out.write(ints(shares.size, 0, status))
        return out.toByteArray()
    }

    private fun responsePdu(body: ByteArray, flags: Int): ByteArray {
        val size = 24 + body.size
        return byteArrayOf(5, 0, 2, flags.toByte(), 0x10, 0, 0, 0, size.toByte(), (size shr 8).toByte(), 0, 0) +
            ByteArray(12) + body
    }

    @Test
    fun filterHidesAdminAndNonDiskShares() {
        val shares = listOf(
            SmbShareInfo("Media", 0),
            SmbShareInfo("C$", 0x80000000.toInt()),
            SmbShareInfo("IPC$", 0x80000003.toInt()),
            SmbShareInfo("tersembunyi$", 0),
            SmbShareInfo("Printer", 1),
            SmbShareInfo("arsip", 0),
            SmbShareInfo("Temp", 0x40000000),
            SmbShareInfo("", 0)
        )
        assertEquals(listOf("arsip", "Media", "Temp"), selectableShareNames(shares))
    }

    @Test
    fun parsesShareListIncludingOddAndUnicodeNames() {
        val shares = listOf(SmbShareInfo("Media", 0), SmbShareInfo("Foto Ünïk", 0), SmbShareInfo("IPC$", -2147483645))
        assertEquals(shares, SrvsvcCodec.parseShareEnum(stub(shares)))
        assertEquals(emptyList<SmbShareInfo>(), SrvsvcCodec.parseShareEnum(stub(emptyList())))
    }

    @Test
    fun errorStatusAndMalformedDataThrowIoException() {
        val good = stub(listOf(SmbShareInfo("Media", 0)))
        assertThrows(IOException::class.java) { SrvsvcCodec.parseShareEnum(stub(emptyList(), status = 5)) }
        assertThrows(IOException::class.java) { SrvsvcCodec.parseShareEnum(ByteArray(2)) }
        assertThrows(IOException::class.java) {
            SrvsvcCodec.parseShareEnum(good.copyOf(40) + ints(0))
        }
        assertThrows(IOException::class.java) {
            SrvsvcCodec.parseShareEnum(ints(1, 1, 1, Int.MAX_VALUE, 1, Int.MAX_VALUE, 0))
        }
    }

    @Test
    fun reassemblesFragmentsDeliveredInPieces() {
        val body = ByteArray(100) { it.toByte() }
        val chunks = ArrayDeque(
            listOf(responsePdu(body.copyOf(60), 1), responsePdu(body.copyOfRange(60, 100), 2))
                .flatMap { pdu -> pdu.toList().chunked(7).map { it.toByteArray() } }
        )
        // Potongan tidak melintasi batas PDU, seperti pipe mode pesan.
        val stub = SrvsvcCodec.readResponseStub { buffer ->
            val next = chunks.removeFirst()
            next.copyInto(buffer)
            next.size
        }
        assertArrayEquals(body, stub)
    }

    @Test
    fun requestsAreWellFormed() {
        val bind = SrvsvcCodec.bindRequest()
        assertEquals(72, bind.size)
        assertEquals(72, bind[8].toInt())
        val request = SrvsvcCodec.shareEnumRequest()
        assertEquals(request.size, request[8].toInt())
        assertEquals(15, request[22].toInt())
    }

    /** Server yang mengulang [pdu] tanpa akhir; dibatasi supaya regresi gagal, bukan menggantung. */
    private fun endless(pdu: ByteArray): (ByteArray) -> Int {
        var calls = 0
        return { buffer ->
            check(++calls <= 5_000) { "loop tidak berhenti" }
            pdu.copyInto(buffer)
            pdu.size
        }
    }

    @Test
    fun endlessFragmentsWithoutLastFlagAreRejected() {
        assertThrows(IOException::class.java) {
            SrvsvcCodec.readResponseStub(endless(responsePdu(ByteArray(0), 0)))
        }
        assertThrows(IOException::class.java) {
            SrvsvcCodec.readResponseStub(endless(responsePdu(ByteArray(1), 0)))
        }
    }

    @Test
    fun overlongShareNamesAreDropped() {
        val shares = listOf(SmbShareInfo("a".repeat(80), 0), SmbShareInfo("b".repeat(81), 0))
        assertEquals(listOf("a".repeat(80)), selectableShareNames(shares))
    }
}
