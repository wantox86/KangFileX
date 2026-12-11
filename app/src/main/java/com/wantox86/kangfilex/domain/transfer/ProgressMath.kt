package com.wantox86.kangfilex.domain.transfer

/**
 * Hitungan progres yang aman untuk ukuran sangat besar (>2 GiB, >4 GiB, bahkan mendekati batas Long).
 * Semuanya berbasis Long/Double; tidak ada konversi Int pada ukuran byte dan tidak ada `bytes * 100`
 * yang bisa meluap.
 */
object ProgressMath {

    /** Pecahan 0.0..1.0; 0.0 bila [total] <= 0. Nilai di luar rentang dijepit. */
    fun fraction(done: Long, total: Long): Double {
        if (total <= 0L) return 0.0
        val d = done.coerceIn(0L, total)
        return (d.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
    }

    /**
     * Persen bulat 0..100 (dibulatkan ke bawah). `done * 100` aman di Long selama total < 2^56 (~72 PB, jauh di
     * atas ukuran file nyata); di atas itu memakai Double agar tidak pernah meluap.
     */
    fun percent(done: Long, total: Long): Int {
        if (total <= 0L) return 0
        val d = done.coerceIn(0L, total)
        if (d == total) return 100
        return if (total < (1L shl 56)) {
            ((d * 100L) / total).toInt()
        } else {
            (fraction(d, total) * 100.0).toInt().coerceIn(0, 100)
        }
    }
}
