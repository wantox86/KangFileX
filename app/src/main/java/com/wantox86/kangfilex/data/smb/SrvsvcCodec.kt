package com.wantox86.kangfilex.data.smb

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Satu share hasil NetShareEnum level 1. */
data class SmbShareInfo(val name: String, val type: Int)

/**
 * Share yang layak dipilih pengguna: hanya share disk, tanpa share admin/tersembunyi (berakhiran `$`).
 */
internal fun selectableShareNames(shares: List<SmbShareInfo>): List<String> =
    shares.asSequence()
        .filter { it.type and SHARE_BASE_TYPE_MASK == SHARE_TYPE_DISK }
        .map { it.name }
        .filter { it.isNotBlank() && it.length <= MAX_SHARE_NAME_LENGTH && !it.endsWith("$") }
        .distinct()
        .sortedBy { it.lowercase() }
        .toList()

private const val SHARE_BASE_TYPE_MASK = 0x0FFFFFFF
private const val SHARE_TYPE_DISK = 0
/** Batas nama share menurut [MS-SRVS]; nama lebih panjang dari server diabaikan. */
private const val MAX_SHARE_NAME_LENGTH = 80

/**
 * Encoder/decoder minimal DCE/RPC untuk satu panggilan SRVSVC NetrShareEnum ([MS-SRVS] 3.1.4.8, NDR
 * little-endian, tanpa auth di level RPC). Jawaban server dianggap tidak tepercaya: semua pembacaan dicek batas.
 */
internal object SrvsvcCodec {

    private const val PTYPE_REQUEST = 0
    private const val PTYPE_RESPONSE = 2
    private const val PTYPE_BIND = 11
    private const val PTYPE_BIND_ACK = 12
    private const val FLAG_LAST = 0x02
    private const val HEADER_SIZE = 16
    private const val RESPONSE_HEADER_SIZE = 24
    private const val OPNUM_SHARE_ENUM = 15
    const val MAX_FRAGMENT = 4280
    private const val MAX_STUB_BYTES = 1 shl 20
    private const val MAX_ENTRIES = 4096
    private const val MAX_FRAGMENTS = 512

    private val SRVSVC_UUID = uuidBytes(0x4b324fc8, 0x1670, 0x01d3, "12785a47bf6ee188")
    private val NDR_UUID = uuidBytes(0x8a885d04.toInt(), 0x1ceb, 0x11c9, "9fe808002b104860")

    private fun uuidBytes(a: Int, b: Int, c: Int, tail: String): ByteArray =
        le(16).putInt(a).putShort(b.toShort()).putShort(c.toShort())
            .put(ByteArray(8) { tail.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
            .array()

    private fun le(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun pdu(type: Int, callId: Int, body: ByteArray): ByteArray =
        le(HEADER_SIZE + body.size)
            .put(5).put(0).put(type.toByte()).put(3)
            .put(0x10).put(0).put(0).put(0)
            .putShort((HEADER_SIZE + body.size).toShort()).putShort(0)
            .putInt(callId)
            .put(body)
            .array()

    fun bindRequest(): ByteArray = pdu(
        PTYPE_BIND,
        1,
        le(56)
            .putShort(MAX_FRAGMENT.toShort()).putShort(MAX_FRAGMENT.toShort()).putInt(0)
            .put(1).put(0).putShort(0)
            .putShort(0).put(1).put(0)
            .put(SRVSVC_UUID).putShort(3).putShort(0)
            .put(NDR_UUID).putInt(2)
            .array()
    )

    fun shareEnumRequest(): ByteArray {
        val stub = le(40)
            .putInt(0) // ServerName: pointer null
            .putInt(1).putInt(1) // Level + diskriminan union
            .putInt(0x00020000) // pointer container
            .putInt(0).putInt(0) // EntriesRead, Buffer null
            .putInt(-1) // PreferedMaximumLength: tanpa batas
            .putInt(0x00020004).putInt(0) // ResumeHandle
        val bytes = stub.array().copyOf(stub.position())
        val body = le(8 + bytes.size)
            .putInt(bytes.size).putShort(0).putShort(OPNUM_SHARE_ENUM.toShort())
            .put(bytes)
            .array()
        return pdu(PTYPE_REQUEST, 2, body)
    }

    /** Membaca satu PDU utuh memakai [read] (boleh mengembalikan potongan). */
    fun readPdu(read: (ByteArray) -> Int): ByteArray {
        val collected = ByteArrayOutputStream()
        val buffer = ByteArray(MAX_FRAGMENT)
        var expected = HEADER_SIZE
        while (collected.size() < expected) {
            val n = read(buffer)
            if (n <= 0) throw IOException("Jawaban RPC terpotong")
            collected.write(buffer, 0, n)
            if (collected.size() >= HEADER_SIZE) {
                val header = collected.toByteArray()
                expected = (header[8].toInt() and 0xFF) or ((header[9].toInt() and 0xFF) shl 8)
                if (expected < HEADER_SIZE) throw IOException("Panjang fragmen RPC tidak valid")
            }
        }
        return collected.toByteArray().copyOf(expected)
    }

    fun checkBindAck(pdu: ByteArray) {
        parsing {
            if (pdu[2].toInt() != PTYPE_BIND_ACK) throw IOException("Bind RPC ditolak")
            val buf = ByteBuffer.wrap(pdu).order(ByteOrder.LITTLE_ENDIAN)
            val addressLength = buf.getShort(24).toInt() and 0xFFFF
            val resultList = (26 + addressLength + 3) and 3.inv()
            if (buf.getShort(resultList + 4).toInt() != 0) throw IOException("Antarmuka SRVSVC ditolak")
        }
    }

    /** Menggabungkan stub dari semua fragmen jawaban. */
    fun readResponseStub(read: (ByteArray) -> Int): ByteArray {
        val stub = ByteArrayOutputStream()
        repeat(MAX_FRAGMENTS) {
            val pdu = readPdu(read)
            if (pdu[2].toInt() != PTYPE_RESPONSE || pdu.size < RESPONSE_HEADER_SIZE) {
                throw IOException("Server menolak permintaan daftar share")
            }
            val last = pdu[3].toInt() and FLAG_LAST != 0
            if (!last && pdu.size == RESPONSE_HEADER_SIZE) throw IOException("Fragmen RPC kosong")
            stub.write(pdu, RESPONSE_HEADER_SIZE, pdu.size - RESPONSE_HEADER_SIZE)
            if (stub.size() > MAX_STUB_BYTES) throw IOException("Jawaban RPC terlalu besar")
            if (last) return stub.toByteArray()
        }
        throw IOException("Terlalu banyak fragmen RPC")
    }

    fun parseShareEnum(stub: ByteArray): List<SmbShareInfo> = parsing {
        val buf = ByteBuffer.wrap(stub).order(ByteOrder.LITTLE_ENDIAN)
        // Kode error ada di 4 byte terakhir apa pun isi struktur sebelumnya.
        val status = buf.getInt(stub.size - 4)
        if (status != 0) throw IOException("Daftar share gagal (kode $status)")
        if (buf.getInt() != 1) throw IOException("Level share tidak dikenal")
        buf.getInt() // diskriminan
        if (buf.getInt() == 0) return@parsing emptyList()
        val count = buf.getInt()
        if (buf.getInt() == 0 || count == 0) return@parsing emptyList()
        if (count !in 0..MAX_ENTRIES || buf.getInt() != count) throw IOException("Jumlah share tidak valid")
        class Entry(val namePointer: Int, val type: Int, val remarkPointer: Int)
        val entries = List(count) { Entry(buf.getInt(), buf.getInt(), buf.getInt()) }
        entries.map { entry ->
            val name = if (entry.namePointer != 0) readString(buf) else ""
            if (entry.remarkPointer != 0) readString(buf)
            SmbShareInfo(name, entry.type)
        }
    }

    /** Conformant varying string UTF-16LE, dengan padding ke kelipatan 4. */
    private fun readString(buf: ByteBuffer): String {
        buf.getInt() // max count
        buf.getInt() // offset
        val chars = buf.getInt()
        if (chars < 0 || chars > buf.remaining() / 2) throw IOException("String RPC tidak valid")
        val bytes = ByteArray(chars * 2)
        buf.get(bytes)
        val padded = (buf.position() + 3) and 3.inv()
        buf.position(minOf(padded, buf.limit()))
        return String(bytes, Charsets.UTF_16LE).trimEnd('\u0000')
    }

    private fun <T> parsing(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw e
    } catch (e: RuntimeException) {
        throw IOException("Jawaban RPC tidak valid", e)
    }
}
