package com.wantox86.kangfilex.presentation.model

/**
 * Utilitas sanitasi teks nama berkas/folder khusus untuk TAMPILAN UI.
 *
 * Membuang karakter kontrol bidi (override, embedding, isolate, dan directional mark)
 * agar urutan teks atau ekstensi berkas tidak dapat dimanipulasi secara visual
 * (mis. karakter RLO `U+202E` yang membalik tampilan ekstensi).
 *
 * **PENTING:** Hasil [safe] hanya boleh dipakai untuk TAMPILAN teks yang dirender di UI.
 * JANGAN pernah memakai hasil [safe] untuk operasi berkas (path, rename, copy, delete,
 * nilai awal text field rename, atau perbandingan nama).
 */
object DisplayNames {

    /**
     * Membuang karakter kontrol bidi dari [name] untuk kebutuhan tampilan UI.
     *
     * Karakter yang dibuang (tanpa diganti spasi):
     * - `U+202A..U+202E` (LRE, RLE, PDF, LRO, RLO)
     * - `U+2066..U+2069` (LRI, RLI, FSI, PDI)
     * - `U+200E`, `U+200F` (LRM, RLM)
     * - `U+061C` (ALM)
     *
     * Karakter lain termasuk ZWJ (`U+200D`), ZWNJ (`U+200C`), variation selector (`U+FE0F`),
     * emoji, spasi, serta huruf RTL asli (Arab/Ibrani) tetap dipertahankan utuh.
     * Bila [name] tidak memuat karakter kontrol bidi, instance [name] yang sama dikembalikan.
     */
    fun safe(name: String): String {
        val len = name.length
        var firstBidiIndex = -1
        for (i in 0 until len) {
            if (isBidiControl(name[i])) {
                firstBidiIndex = i
                break
            }
        }
        if (firstBidiIndex == -1) return name

        val sb = StringBuilder(len - 1)
        if (firstBidiIndex > 0) {
            sb.append(name, 0, firstBidiIndex)
        }
        for (i in firstBidiIndex + 1 until len) {
            val c = name[i]
            if (!isBidiControl(c)) {
                sb.append(c)
            }
        }
        return sb.toString()
    }

    /** Penanda terlihat pengganti satu karakter kontrol bidi pada [markBidiControls]. */
    const val BIDI_MARKER = '\u26A0'

    fun hasBidiControls(name: String): Boolean = name.any(::isBidiControl)

    /**
     * Untuk tampilan field yang bisa diedit: tiap karakter kontrol bidi diganti TEPAT satu
     * [BIDI_MARKER] sehingga panjang dan offset kursor tidak berubah, sementara nilai aslinya
     * tetap utuh.
     */
    fun markBidiControls(name: String): String =
        String(CharArray(name.length) { if (isBidiControl(name[it])) BIDI_MARKER else name[it] })

    private fun isBidiControl(c: Char): Boolean =
        c in '\u202A'..'\u202E' ||
            c in '\u2066'..'\u2069' ||
            c == '\u200E' ||
            c == '\u200F' ||
            c == '\u061C'
}
