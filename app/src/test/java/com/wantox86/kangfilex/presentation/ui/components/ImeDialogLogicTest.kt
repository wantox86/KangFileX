package com.wantox86.kangfilex.presentation.ui.components

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImeDialogLogicTest {
    @Test
    fun `API di bawah 31 memakai RESIZE dan API 31 ke atas memakai NOTHING`() {
        assertEquals(SOFT_INPUT_ADJUST_RESIZE_FLAG, dialogAdjustFlagFor(29))
        assertEquals(SOFT_INPUT_ADJUST_RESIZE_FLAG, dialogAdjustFlagFor(30))
        assertEquals(SOFT_INPUT_ADJUST_NOTHING_FLAG, dialogAdjustFlagFor(31))
        assertEquals(SOFT_INPUT_ADJUST_NOTHING_FLAG, dialogAdjustFlagFor(35))
    }

    @Test
    fun `changesSince membuang emisi awal yang sama dengan baseline`() = runBlocking {
        assertEquals(listOf(2, 3), flowOf(1, 1, 2, 3).changesSince(1).toList())
    }

    @Test
    fun `changesSince meneruskan emisi awal bila sudah berubah selama scroll pertama`() = runBlocking {
        assertEquals(listOf(5), flowOf(5).changesSince(1).toList())
    }

    @Test
    fun `changesSince meneruskan nilai yang kembali ke baseline sesudah berubah`() = runBlocking {
        assertEquals(listOf(2, 1), flowOf(1, 2, 1).changesSince(1).toList())
    }

    @Test
    fun `header ikut gulir bila sisa ruang di bawahnya tidak cukup untuk satu field`() {
        assertFalse(compactHeaderScrolls(170f, 48f, 1.0f))
        assertTrue(compactHeaderScrolls(130f, 48f, 1.5f))
        // Header bertumpuk (tombol dua baris) jauh lebih tinggi dari 48dp.
        assertTrue(compactHeaderScrolls(230f, 104f, 2.0f))
        assertFalse(compactHeaderScrolls(346f, 104f, 2.0f))
        // Belum terukur: jangan pindahkan.
        assertFalse(compactHeaderScrolls(50f, 0f, 1.0f))
    }

    @Test
    fun `system bar dikurangkan hanya mulai API 35`() {
        assertEquals(568, usableScreenHeightDp(640, 72, 35))
        assertEquals(568, usableScreenHeightDp(568, 72, 30))
    }

    @Test
    fun `layout kompak diputuskan dari tinggi yang tersedia`() {
        assertTrue(useCompactForm(568, 500f))
        assertTrue(useCompactForm(819, 300f))
        assertFalse(useCompactForm(819, 500f))
    }

    @Test
    fun `field lebih tinggi dari viewport mengutamakan pesan error di bawah`() {
        assertEquals(60f to 160f, focusRevealRange(100, 160, 8f, preferBottom = true))
        assertEquals(0f to 160f, focusRevealRange(100, 160, 8f, preferBottom = false))
        assertEquals(-8f to 108f, focusRevealRange(300, 100, 8f, preferBottom = true))
    }
}
