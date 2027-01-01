package com.wantox86.kangfilex.domain.stream

/** Buffer blok yang dipakai ulang antar stream supaya streaming tidak terus-menerus mengalokasi 512 KB. */
class BlockPool(val blockSize: Int, private val maxFree: Int = 16) {
    private val free = ArrayList<ByteArray>()

    val freeCount: Int
        @Synchronized get() = free.size

    @Synchronized
    fun take(): ByteArray = if (free.isEmpty()) ByteArray(blockSize) else free.removeAt(free.size - 1)

    @Synchronized
    fun give(buffer: ByteArray) {
        if (buffer.size == blockSize && free.size < maxFree) free.add(buffer)
    }

    @Synchronized
    fun clear() = free.clear()
}
