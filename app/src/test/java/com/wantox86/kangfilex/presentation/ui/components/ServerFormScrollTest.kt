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
    fun dialogSoftInputModeForReplacesAdjustBitsWithResize() {
        val adjustUnspecified = 0x00
        val adjustPan = 0x20
        val adjustNothing = 0x30

        assertEquals(SOFT_INPUT_ADJUST_RESIZE_FLAG, dialogSoftInputModeFor(adjustUnspecified))
        assertEquals(SOFT_INPUT_ADJUST_RESIZE_FLAG, dialogSoftInputModeFor(adjustPan))
        assertEquals(SOFT_INPUT_ADJUST_RESIZE_FLAG, dialogSoftInputModeFor(adjustNothing))
        assertEquals(
            SOFT_INPUT_ADJUST_RESIZE_FLAG,
            dialogSoftInputModeFor(SOFT_INPUT_ADJUST_RESIZE_FLAG)
        )
    }

    @Test
    fun dialogSoftInputModeForPreservesStateAndOtherFlags() {
        val stateVisible = 0x04
        val stateAlwaysHidden = 0x03
        val isForwardNavigation = 0x100
        val adjustPan = 0x20

        assertEquals(
            stateVisible or SOFT_INPUT_ADJUST_RESIZE_FLAG,
            dialogSoftInputModeFor(stateVisible or adjustPan)
        )
        assertEquals(
            stateAlwaysHidden or SOFT_INPUT_ADJUST_RESIZE_FLAG,
            dialogSoftInputModeFor(stateAlwaysHidden)
        )
        assertEquals(
            isForwardNavigation or stateVisible or SOFT_INPUT_ADJUST_RESIZE_FLAG,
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
}
