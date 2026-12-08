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

    @Test
    fun compactActionsStackedThresholdConstantIs420Dp() {
        assertEquals(420, COMPACT_ACTIONS_STACKED_MAX_EFFECTIVE_WIDTH_DP)
    }

    @Test
    fun compactActionsStackedReturnsTrueForNarrowOrLargeFontEffectiveWidths() {
        assertTrue(compactActionsStacked(screenWidthDp = 320, fontScale = 1.0f))
        assertTrue(compactActionsStacked(screenWidthDp = 320, fontScale = 1.5f))
        assertTrue(compactActionsStacked(screenWidthDp = 360, fontScale = 1.0f))
        assertTrue(compactActionsStacked(screenWidthDp = 411, fontScale = 1.0f))
        assertTrue(compactActionsStacked(screenWidthDp = 600, fontScale = 1.5f))
    }

    @Test
    fun compactActionsStackedReturnsFalseForSufficientEffectiveWidths() {
        assertFalse(compactActionsStacked(screenWidthDp = 480, fontScale = 1.0f))
        assertFalse(compactActionsStacked(screenWidthDp = 800, fontScale = 1.0f))
        assertFalse(compactActionsStacked(screenWidthDp = 800, fontScale = 1.5f))
    }

    @Test
    fun compactActionsStackedClampsFontScaleBelowOneToOne() {
        assertTrue(compactActionsStacked(screenWidthDp = 400, fontScale = 0.8f))
        assertFalse(compactActionsStacked(screenWidthDp = 420, fontScale = 0.5f))
    }

    @Test
    fun compactTitleVisibleHidesTitleOnlyWhenImeIsVisible() {
        assertTrue(compactTitleVisible(imeVisible = false))
        assertFalse(compactTitleVisible(imeVisible = true))
    }
}
