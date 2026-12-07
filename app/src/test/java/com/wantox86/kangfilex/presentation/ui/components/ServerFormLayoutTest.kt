package com.wantox86.kangfilex.presentation.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerFormLayoutTest {

    @Test
    fun compactThresholdConstantIs600Dp() {
        assertEquals(600, COMPACT_FORM_SCREEN_HEIGHT_DP)
    }

    @Test
    fun heightsBelowThresholdUseCompactLayout() {
        val compactHeights = listOf(360, 411, 450, 599)
        for (heightDp in compactHeights) {
            assertTrue("Expected $heightDp dp to use compact layout", isCompactFormHeight(heightDp))
        }
    }

    @Test
    fun heightsAtOrAboveThresholdUseRegularLayout() {
        val regularHeights = listOf(600, 640, 800, 1000)
        for (heightDp in regularHeights) {
            assertFalse("Expected $heightDp dp to use regular layout", isCompactFormHeight(heightDp))
        }
    }
}
