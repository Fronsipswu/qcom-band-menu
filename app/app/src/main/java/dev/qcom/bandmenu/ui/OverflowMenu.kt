package dev.qcom.bandmenu.ui

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.DropdownColors
import top.yukonga.miuix.kmp.basic.DropdownDefaults
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.window.WindowListPopup

/**
 * Drop-in replacement for miuix's `WindowIconDropdownMenu` for menus with more
 * than 8 rows/dividers or dynamic items (e.g. `Debug logging` -> `Save debug log`,
 * `Enable replay` -> `Save logs`).
 *
 * miuix's `ListPopupColumn` hardcodes `MAX_ITEMS_FOR_WIDTH = 8` and
 * `MAX_ITEMS_FOR_HEIGHT = 8` (counting dividers as items), so inserting a row
 * near the top pushes wider/taller items past index 7 and shrinks the popup.
 * Measuring every child avoids that while keeping the exact miuix look and
 * scrolling automatically when taller than the window.
 */
@Composable
fun OverflowMenu(
    entries: List<DropdownEntry>,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    maxHeight: Dp? = null,
    dropdownColors: DropdownColors = DropdownDefaults.dropdownColors(),
    collapseOnSelection: Boolean = entries.size <= 1,
    content: @Composable () -> Unit
) {
    val isExpanded = remember { mutableStateOf(false) }
    val isHoldDown = remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    val currentHaptic by rememberUpdatedState(haptic)
    val nonEmptyEntries = entries.filter { it.items.isNotEmpty() }
    val currentEntries by rememberUpdatedState(nonEmptyEntries)
    val currentCollapse by rememberUpdatedState(collapseOnSelection)
    val actualEnabled = enabled && nonEmptyEntries.isNotEmpty()

    Box(modifier = modifier) {
        IconButton(
            onClick = {
                if (actualEnabled) {
                    val next = !isExpanded.value
                    isExpanded.value = next
                    if (next) {
                        isHoldDown.value = true
                        currentHaptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                    }
                }
            },
            enabled = actualEnabled,
            holdDownState = isHoldDown.value,
            content = content
        )
        if (nonEmptyEntries.isNotEmpty()) {
            WindowListPopup(
                show = isExpanded.value,
                alignment = PopupPositionProvider.Align.End,
                onDismissRequest = { isExpanded.value = false },
                onDismissFinished = { isHoldDown.value = false },
                maxHeight = maxHeight
            ) {
                val dismiss = LocalDismissState.current
                val currentDismiss by rememberUpdatedState(dismiss)
                val onItemClicked: (Int, Int) -> Unit = remember {
                    { entryIdx, itemIdx ->
                        currentHaptic.performHapticFeedback(HapticFeedbackType.Confirm)
                        currentEntries.getOrNull(entryIdx)?.items?.getOrNull(itemIdx)?.onClick?.invoke()
                        if (currentCollapse) currentDismiss?.invoke()
                    }
                }
                FullMenuColumn {
                    val lastEntryIdx = nonEmptyEntries.lastIndex
                    nonEmptyEntries.forEachIndexed { entryIdx, entry ->
                        val lastItemIdx = entry.items.lastIndex
                        val isFirstEntry = entryIdx == 0
                        val isLastEntry = entryIdx == lastEntryIdx
                        entry.items.forEachIndexed { itemIdx, option ->
                            key(entryIdx, itemIdx) {
                                DropdownImpl(
                                    item = option,
                                    optionSize = entry.items.size,
                                    isSelected = option.selected,
                                    index = itemIdx,
                                    dropdownColors = dropdownColors,
                                    enabled = entry.enabled && option.enabled,
                                    isFirst = isFirstEntry && itemIdx == 0,
                                    isLast = isLastEntry && itemIdx == lastItemIdx,
                                    onSelectedIndexChange = { idx -> onItemClicked(entryIdx, idx) }
                                )
                            }
                        }
                        if (entryIdx != lastEntryIdx) {
                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                                thickness = 1.5.dp
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FullMenuColumn(content: @Composable () -> Unit) {
    val scrollState = rememberScrollState()
    val measurePolicy = remember {
        object : MeasurePolicy {
            override fun MeasureScope.measure(
                measurables: List<Measurable>,
                constraints: Constraints
            ): MeasureResult {
                val minPx = 200.dp.roundToPx()
                val maxPx = 288.dp.roundToPx()
                var maxIntrinsic = 0
                for (i in measurables.indices) {
                    val w = measurables[i].maxIntrinsicWidth(Constraints.Infinity)
                    if (w > maxIntrinsic) maxIntrinsic = w
                }
                val upper = maxOf(maxPx, constraints.minWidth).coerceAtMost(constraints.maxWidth)
                val lower = maxOf(minPx, constraints.minWidth).coerceAtMost(upper)
                val listWidth = maxIntrinsic.coerceIn(lower, upper)

                val childConstraints = Constraints(
                    minWidth = listWidth,
                    maxWidth = listWidth,
                    minHeight = 0,
                    maxHeight = Constraints.Infinity
                )
                val placeables = ArrayList<Placeable>(measurables.size)
                var listHeight = 0
                for (i in measurables.indices) {
                    val p = measurables[i].measure(childConstraints)
                    placeables.add(p)
                    listHeight += p.height
                }
                return layout(listWidth, listHeight) {
                    var currentY = 0
                    for (i in placeables.indices) {
                        placeables[i].placeRelative(0, currentY)
                        currentY += placeables[i].height
                    }
                }
            }
        }
    }
    Layout(
        content = content,
        modifier = Modifier
            .focusGroup()
            .verticalScroll(state = scrollState),
        measurePolicy = measurePolicy
    )
}
