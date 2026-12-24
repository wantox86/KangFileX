package com.wantox86.kangfilex.data.net

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/** Query NetBIOS node status (NBSTAT, UDP 137) best effort untuk mendapatkan nama komputer. */
internal object NetBiosName {

    private const val PORT = 137
    private const val HEADER_SIZE = 12
    private const val NAME_ENTRY_SIZE = 18
    private const val TYPE_NBSTAT = 0x21

    fun request(): ByteArray {
        // Header (id, flags, 1 pertanyaan) + nama wildcard "*" ter-encode + tipe NBSTAT + kelas IN.
        val header = byteArrayOf(0x4B, 0x46, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0)
        val name = "CK" + "A".repeat(30)
        return header + byteArrayOf(32) + name.toByteArray(Charsets.US_ASCII) +
            byteArrayOf(0, 0, TYPE_NBSTAT.toByte(), 0, 1)
    }

    /** Nama workstation unik (suffix 0x00) dari jawaban node status, atau null bila tidak ada/rusak. */
    fun parseResponse(data: ByteArray, length: Int = data.size): String? {
        fun byteAt(i: Int) = data[i].toInt() and 0xFF
        if (length > data.size || length < HEADER_SIZE) return null
        // Lewati nama pada record jawaban (label berurutan diakhiri 0, atau pointer 2 byte).
        var pos = HEADER_SIZE
        while (pos < length && byteAt(pos) != 0 && byteAt(pos) and 0xC0 != 0xC0) pos += byteAt(pos) + 1
        if (pos >= length) return null
        pos += if (byteAt(pos) == 0) 1 else 2
        if (pos + 10 >= length) return null
        if ((byteAt(pos) shl 8 or byteAt(pos + 1)) != TYPE_NBSTAT) return null
        pos += 10 // type, class, ttl, rdlength
        val count = byteAt(pos++)
        repeat(count) {
            if (pos + NAME_ENTRY_SIZE > length) return null
            val suffix = byteAt(pos + 15)
            val isGroup = byteAt(pos + 16) and 0x80 != 0
            if (suffix == 0 && !isGroup) {
                val name = String(data, pos, 15, Charsets.US_ASCII).trim()
                if (name.isNotEmpty() && name.all { it.code in 0x20..0x7E }) return name
            }
            pos += NAME_ENTRY_SIZE
        }
        return null
    }

    /** Gagal [bind] berarti tidak ada paket yang dikirim (hasil null). */
    fun query(
        host: String,
        timeoutMillis: Int,
        port: Int = PORT,
        bind: (DatagramSocket) -> Unit = {}
    ): String? = runCatching {
        DatagramSocket().use { socket ->
            bind(socket)
            socket.soTimeout = timeoutMillis
            val address = InetAddress.getByName(host)
            socket.connect(address, port)
            val request = request()
            socket.send(DatagramPacket(request, request.size))
            val buffer = ByteArray(1024)
            val response = DatagramPacket(buffer, buffer.size)
            socket.receive(response)
            parseResponse(buffer, response.length)
        }
    }.getOrNull()
}
