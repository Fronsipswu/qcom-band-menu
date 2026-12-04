package dev.qcom.bandmenu.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round

/** Same fling threshold as Compose's pager snapping (PagerDefaults). */
internal val SettleVelocityThreshold = 400.dp

/** Page settle: stiffer than the default snap spring, whose long, barely
 *  visible tail kept the pager scrolling, and a tap during a scroll only stops
 *  it (the page's controls didn't react for a moment after a swipe). */
internal val PageSettleSpec = spring<Float>(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = Spring.StiffnessMedium
)

private const val PagerOffBoundaryThreshold = 0.001f
private const val IdleSettleDelayMs = 50L

/** Target page when settling an off-boundary pager from a child fling. */
internal fun pagerSettleTarget(
    currentPage: Int,
    offsetFraction: Float,
    pageCount: Int,
    velocityX: Float,
    velocityY: Float,
    thresholdPx: Float,
    isLtr: Boolean
): Int {
    if (pageCount <= 1) return 0
    val position = currentPage + offsetFraction
    // Off a page boundary this pager was dragged sideways, so it settles
    // whatever the release: a thumb lifting on a slight vertical arc
    // (|vx| < |vy|) used to leave it between pages. Only a mostly horizontal
    // release picks the direction.
    val horizontal = abs(velocityX) >= abs(velocityY)
    // Finger moving toward the start of the layout = next page.
    val towardNext = if (isLtr) -velocityX else velocityX
    return when {
        horizontal && towardNext > thresholdPx -> ceil(position)
        horizontal && towardNext < -thresholdPx -> floor(position)
        else -> round(position)
    }.toInt().coerceIn(0, pageCount - 1)
}

/**
 * Settles [pagerState] when a nested horizontal scrollable (e.g. a SIM pager,
 * `TabRowWithContour`'s `LazyRow`, or a card pager) handed its unconsumed drag
 * up via `onPostScroll` but kept the release fling for itself. Compose's own
 * `DefaultPagerNestedScrollConnection.onPostFling` swallows remaining horizontal
 * velocity before the pager's `ScrollableNode` sees it, so settling in
 * `onPreFling` prevents the pager from freezing midway between pages.
 */
@Composable
internal fun rememberSettleAfterChildFling(pagerState: PagerState): NestedScrollConnection {
    val density = LocalDensity.current
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    return remember(pagerState, density, isLtr) {
        object : NestedScrollConnection {
            override suspend fun onPreFling(available: Velocity): Velocity {
                val offset = pagerState.currentPageOffsetFraction
                if (abs(offset) < PagerOffBoundaryThreshold) return Velocity.Zero
                val threshold = with(density) { SettleVelocityThreshold.toPx() }
                val target = pagerSettleTarget(
                    currentPage = pagerState.currentPage,
                    offsetFraction = offset,
                    pageCount = pagerState.pageCount,
                    velocityX = available.x,
                    velocityY = available.y,
                    thresholdPx = threshold,
                    isLtr = isLtr
                )
                // Run the settle here, not in a separate coroutine: the child's
                // fling carries on only after it (with horizontal velocity taken).
                try {
                    pagerState.animateScrollToPage(target, animationSpec = PageSettleSpec)
                } catch (_: CancellationException) {
                    // A new touch took over; let it.
                }
                return Velocity(available.x, 0f)
            }
        }
    }
}

/**
 * Safety net for any pager whose fling was swallowed or cancelled mid-page
 * (for example, rapid interrupted swipes or `DefaultPagerNestedScrollConnection`
 * cancelling a nested `SideEffect` fling). Waits briefly after scrolling stops
 * so the normal drag-to-fling handoff is never interrupted, then snaps any
 * remaining off-boundary offset to the nearest page.
 */
@Composable
internal fun SettlePagerWhenIdle(pagerState: PagerState) {
    LaunchedEffect(pagerState) {
        snapshotFlow {
            !pagerState.isScrollInProgress &&
                pagerState.pageCount > 0 &&
                abs(pagerState.currentPageOffsetFraction) > PagerOffBoundaryThreshold
        }.collectLatest { stuckOffBoundary ->
            if (!stuckOffBoundary) return@collectLatest
            delay(IdleSettleDelayMs)
            if (!pagerState.isScrollInProgress &&
                pagerState.pageCount > 0 &&
                abs(pagerState.currentPageOffsetFraction) > PagerOffBoundaryThreshold
            ) {
                val target = round(pagerState.currentPage + pagerState.currentPageOffsetFraction)
                    .toInt().coerceIn(0, pagerState.pageCount - 1)
                try {
                    pagerState.animateScrollToPage(target, animationSpec = PageSettleSpec)
                } catch (_: CancellationException) {
                    // A new touch or scroll took over; let it.
                }
            }
        }
    }
}
