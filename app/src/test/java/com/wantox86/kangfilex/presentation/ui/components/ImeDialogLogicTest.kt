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
    fun `API 29 memakai RESIZE dan API 30 ke atas memakai NOTHING`() {
        assertEquals(SOFT_INPUT_ADJUST_RESIZE_FLAG, dialogAdjustFlagFor(29))
        assertEquals(SOFT_INPUT_ADJUST_NOTHING_FLAG, dialogAdjustFlagFor(30))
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
    fun `header ikut gulir hanya bila tinggi tidak cukup`() {
        assertFalse(compactHeaderScrolls(170f, 1.0f))
        assertFalse(compactHeaderScrolls(170f, 1.5f))
        assertTrue(compactHeaderScrolls(130f, 1.5f))
        assertFalse(compactHeaderScrolls(130f, 1.0f))
        assertTrue(compactHeaderScrolls(100f, 0.85f))
    }
}
