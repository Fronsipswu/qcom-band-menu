package dev.qcom.bandmenu.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.calculateTargetValue
import androidx.compose.animation.core.spring
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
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
private const val VerticalScrollSlopFactor = 1.5f

/**
 * Raises `touchSlop` for a vertically scrollable container inside a horizontal
 * pager so slightly diagonal horizontal swipes (30–50°, which Compose 1.11's
 * 30° angle check otherwise hands to vertical scroll) are claimed by the pager
 * instead of bouncing the page vertically. Call `restoreBaseSlop { ... }`
 * around children so inner pagers and tap targets keep the system touch slop.
 */
@Composable
internal fun WithVerticalScrollSlop(
    factor: Float = VerticalScrollSlopFactor,
    content: @Composable (restoreBaseSlop: @Composable (@Composable () -> Unit) -> Unit) -> Unit
) {
    val base = LocalViewConfiguration.current
    val verticalConfig = remember(base, factor) {
        object : ViewConfiguration by base {
            override val touchSlop: Float get() = base.touchSlop * factor
        }
    }
    CompositionLocalProvider(LocalViewConfiguration provides verticalConfig) {
        content { inner ->
            CompositionLocalProvider(LocalViewConfiguration provides base, content = inner)
        }
    }
}

/**
 * Target page when settling an off-boundary pager from a child fling.
 *
 * Uses [projectedDeltaPages] (from spline decay of the release velocity divided
 * by page size) so a deliberate swipe dragged 30–48% across the screen and
 * released at a moderate velocity advances naturally, matching Compose's own
 * `SnapFlingBehavior`, instead of snapping back below a hard 400 dp/s cutoff.
 */
internal fun pagerSettleTarget(
    currentPage: Int,
    offsetFraction: Float,
    pageCount: Int,
    velocityX: Float,
    velocityY: Float,
    thresholdPx: Float,
    isLtr: Boolean,
    projectedDeltaPages: Float = 0f
): Int {
    if (pageCount <= 1) return 0
    val position = currentPage + offsetFraction
    // Off a page boundary this pager was dragged sideways, so it settles
    // whatever the release: a thumb lifting on a slight vertical arc
    // (|vx| < |vy|) used to leave it between pages. Only a mostly horizontal
    // release picks the direction or projects forward.
    val horizontal = abs(velocityX) >= abs(velocityY)
    // Finger moving toward the start of the layout = next page.
    val towardNext = if (isLtr) -velocityX else velocityX
    val rawTarget = when {
        horizontal && towardNext > thresholdPx -> ceil(position)
        horizontal && towardNext < -thresholdPx -> floor(position)
        horizontal -> {
            val projected = (position + projectedDeltaPages)
                .coerceIn(floor(position), ceil(position))
            round(projected)
        }
        else -> round(position)
    }
    return rawTarget.toInt().coerceIn(0, pageCount - 1)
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
    val decaySpec = rememberSplineBasedDecay<Float>()
    return remember(pagerState, density, isLtr, decaySpec) {
        object : NestedScrollConnection {
            override suspend fun onPreFling(available: Velocity): Velocity {
                val offset = pagerState.currentPageOffsetFraction
                if (abs(offset) < PagerOffBoundaryThreshold) return Velocity.Zero
                val threshold = with(density) { SettleVelocityThreshold.toPx() }
                val towardNext = if (isLtr) -available.x else available.x
                val pageSizePx = pagerState.layoutInfo.pageSize + pagerState.layoutInfo.pageSpacing
                val projectedDeltaPages = if (pageSizePx > 0) {
                    decaySpec.calculateTargetValue(0f, towardNext) / pageSizePx
                } else {
                    0f
                }
                val target = pagerSettleTarget(
                    currentPage = pagerState.currentPage,
                    offsetFraction = offset,
                    pageCount = pagerState.pageCount,
                    velocityX = available.x,
                    velocityY = available.y,
                    thresholdPx = threshold,
                    isLtr = isLtr,
                    projectedDeltaPages = projectedDeltaPages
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
