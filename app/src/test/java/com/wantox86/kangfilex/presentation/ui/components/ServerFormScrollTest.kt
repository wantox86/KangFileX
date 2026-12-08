package com.wantox86.kangfilex.presentation.ui.components

import org.junit.Assert.assertEquals
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerFormScrollTest {

    @Test
    fun dialogSoftInputModeForReplacesAdjustBitsWithNothing() {
        val adjustUnspecified = 0x00
        val adjustPan = 0x20
        val adjustResize = 0x10

        assertEquals(SOFT_INPUT_ADJUST_NOTHING_FLAG, dialogSoftInputModeFor(adjustUnspecified))
        assertEquals(SOFT_INPUT_ADJUST_NOTHING_FLAG, dialogSoftInputModeFor(adjustPan))
        assertEquals(SOFT_INPUT_ADJUST_NOTHING_FLAG, dialogSoftInputModeFor(adjustResize))
        assertEquals(
            SOFT_INPUT_ADJUST_NOTHING_FLAG,
            dialogSoftInputModeFor(SOFT_INPUT_ADJUST_NOTHING_FLAG)
        )
    }

    @Test
    fun dialogSoftInputModeForPreservesStateAndOtherFlags() {
        val stateVisible = 0x04
        val stateAlwaysHidden = 0x03
        val isForwardNavigation = 0x100
        val adjustPan = 0x20

        assertEquals(
            stateVisible or SOFT_INPUT_ADJUST_NOTHING_FLAG,
            dialogSoftInputModeFor(stateVisible or adjustPan)
        )
        assertEquals(
            stateAlwaysHidden or SOFT_INPUT_ADJUST_NOTHING_FLAG,
            dialogSoftInputModeFor(stateAlwaysHidden)
        )
        assertEquals(
            isForwardNavigation or stateVisible or SOFT_INPUT_ADJUST_NOTHING_FLAG,
            dialogSoftInputModeFor(isForwardNavigation or stateVisible or adjustPan)
        )
    }

    @Test
    fun awaitImeClosedReturnsTrueWhenInsetReachesZero() = runBlocking {
        assertTrue(awaitImeClosed(flowOf(686, 300, 0), timeoutMs = 500))
    }

    @Test
    fun awaitImeClosedReturnsTrueWhenAlreadyClosed() = runBlocking {
        assertTrue(awaitImeClosed(flowOf(0), timeoutMs = 500))
    }

    @Test
    fun awaitImeClosedReturnsFalseOnTimeoutWhileImeStaysOpen() = runBlocking {
        val stuckOpen = flow {
            emit(686)
            awaitCancellation()
        }
        assertFalse(awaitImeClosed(stuckOpen, timeoutMs = 50))
    }

    @Test
    fun focusRevealMarginKeepsPreferredWhenViewportIsRoomy() {
        // viewport 800 px, field 168 px -> sisa 316 px per sisi > 21 px
        assertEquals(21f, focusRevealMarginPx(800, 168, 21f), 0.001f)
    }

    @Test
    fun focusRevealMarginShrinksWhenViewportBarelyFitsField() {
        // landscape + keyboard teks: viewport 183 px, field 168 px -> margin 7,5 px per sisi
        assertEquals(7.5f, focusRevealMarginPx(183, 168, 21f), 0.001f)
    }

    @Test
    fun focusRevealMarginNeverNegativeWhenFieldTallerThanViewport() {
        assertEquals(0f, focusRevealMarginPx(100, 168, 21f), 0.001f)
    }

    @Test
    fun focusRevealMarginFallsBackToPreferredForUnknownSizes() {
        assertEquals(21f, focusRevealMarginPx(0, 168, 21f), 0.001f)
        assertEquals(21f, focusRevealMarginPx(500, 0, 21f), 0.001f)
    }

    @Test
    fun formScrollViewportStartsAtZeroAndTracksHeight() {
        val vp = FormScrollViewport()
        assertEquals(0, vp.heightPx)
        vp.heightPx = 291
        assertEquals(291, vp.heightPx)
    }
}
