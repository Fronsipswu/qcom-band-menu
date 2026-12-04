package dev.qcom.bandmenu.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PagerSettleTest {

    @Test
    fun ltr_fastForwardFlick_advancesToNextPage() {
        val target = pagerSettleTarget(
            currentPage = 0,
            offsetFraction = 0.2f,
            pageCount = 2,
            velocityX = -1500f,
            velocityY = 100f,
            thresholdPx = 1000f,
            isLtr = true
        )
        assertEquals(1, target)
    }

    @Test
    fun ltr_fastBackwardFlick_returnsToPreviousPage() {
        val target = pagerSettleTarget(
            currentPage = 1,
            offsetFraction = -0.2f,
            pageCount = 2,
            velocityX = 1500f,
            velocityY = 100f,
            thresholdPx = 1000f,
            isLtr = true
        )
        assertEquals(0, target)
    }

    @Test
    fun slowRelease_roundsToNearestPage() {
        assertEquals(
            0,
            pagerSettleTarget(0, 0.4f, 2, -200f, 0f, 1000f, isLtr = true)
        )
        assertEquals(
            1,
            pagerSettleTarget(0, 0.6f, 2, -200f, 0f, 1000f, isLtr = true)
        )
    }

    @Test
    fun mostlyVerticalRelease_stillSettlesToNearestPage() {
        assertEquals(
            1,
            pagerSettleTarget(0, 0.6f, 2, -500f, 2000f, 1000f, isLtr = true)
        )
        assertEquals(
            0,
            pagerSettleTarget(0, 0.35f, 2, -1500f, 2000f, 1000f, isLtr = true)
        )
    }

    @Test
    fun rtl_directionIsMirrored() {
        val target = pagerSettleTarget(
            currentPage = 0,
            offsetFraction = 0.2f,
            pageCount = 2,
            velocityX = 1500f,
            velocityY = 0f,
            thresholdPx = 1000f,
            isLtr = false
        )
        assertEquals(1, target)
    }

    @Test
    fun clampsWithinPageBounds() {
        assertEquals(1, pagerSettleTarget(1, 0.2f, 2, -2000f, 0f, 1000f, isLtr = true))
        assertEquals(0, pagerSettleTarget(0, -0.2f, 2, 2000f, 0f, 1000f, isLtr = true))
        assertEquals(0, pagerSettleTarget(0, 0.3f, 1, -2000f, 0f, 1000f, isLtr = true))
    }
}
