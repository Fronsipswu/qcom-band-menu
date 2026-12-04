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

    @Test
    fun moderateSwipe_usesDecayProjectionToAdvance() {
        // 35% dragged forward with sub-threshold velocity whose decay projects +0.22 pages -> 57% -> next page.
        assertEquals(
            2,
            pagerSettleTarget(
                currentPage = 1,
                offsetFraction = 0.35f,
                pageCount = 4,
                velocityX = -700f,
                velocityY = 50f,
                thresholdPx = 1400f,
                isLtr = true,
                projectedDeltaPages = 0.22f
            )
        )
        // Small accidental drag (15%) with tiny projection (+0.05) stays on page 1.
        assertEquals(
            1,
            pagerSettleTarget(
                currentPage = 1,
                offsetFraction = 0.15f,
                pageCount = 4,
                velocityX = -200f,
                velocityY = 0f,
                thresholdPx = 1400f,
                isLtr = true,
                projectedDeltaPages = 0.05f
            )
        )
    }

    @Test
    fun decayProjection_clampsToAdjacentPageAndRespectsReverseFlick() {
        // Even large projection never skips 2 pages from position 1.35.
        assertEquals(
            2,
            pagerSettleTarget(1, 0.35f, 4, -900f, 0f, 1400f, isLtr = true, projectedDeltaPages = 2.5f)
        )
        // Dragged 60% forward, then pulled back slightly -> cancels back to page 1.
        assertEquals(
            1,
            pagerSettleTarget(1, 0.60f, 4, 600f, 0f, 1400f, isLtr = true, projectedDeltaPages = -0.20f)
        )
        // Vertical lift ignores horizontal projection and rounds raw position.
        assertEquals(
            1,
            pagerSettleTarget(1, 0.35f, 4, -700f, 1500f, 1400f, isLtr = true, projectedDeltaPages = 0.25f)
        )
    }
}
