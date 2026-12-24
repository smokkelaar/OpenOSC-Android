package org.openosc.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The size of the app's window (not of the display: split screen, a folded and unfolded
 * foldable and a desktop window all count) and what fits in it.
 */
@Immutable
data class Screen(val width: Dp, val height: Dp) {
    val landscape: Boolean get() = width > height

    /** Tabs in a rail at the side: height is what a wide window is short of. */
    val rail: Boolean get() = width >= 840.dp || (width >= 600.dp && landscape)

    /** A phone on its side: every row of controls costs trace height. */
    val short: Boolean get() = height < 480.dp

    /** A tablet or an unfolded foldable, usually further from the eyes than a phone. */
    val large: Boolean get() = minOf(width, height) >= 600.dp

    /** Factor for text drawn on the plots. */
    val plotText: Float get() = if (large) 1.2f else 1f

    /** Height of a chart inside a panel or a column: [base] on a phone, more on a tablet. */
    fun chart(base: Dp): Dp = if (large) base * 1.35f else base

    /** Columns of at least a phone's width that fit next to each other. */
    val columns: Int get() = ((width - if (rail) RAIL_WIDTH else 0.dp) / 360.dp).toInt().coerceIn(1, 3)

    companion object {
        val RAIL_WIDTH = 80.dp
    }
}

val LocalScreen = staticCompositionLocalOf { Screen(400.dp, 860.dp) }

@Composable
fun rememberScreen(): Screen {
    val size = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    return remember(size, density) { with(density) { Screen(size.width.toDp(), size.height.toDp()) } }
}

/**
 * Content that keeps its state (typed text, scroll positions, a running panel) when the layout
 * around it changes, for instance when a tablet turns or a foldable opens.
 */
@Composable
fun rememberMovable(content: @Composable () -> Unit): @Composable () -> Unit {
    val latest by rememberUpdatedState(content)
    return remember { movableContentOf { latest() } }
}

/**
 * Groups of controls: under each other in one scrolling page on a phone, next to each other in
 * [columns] that scroll on their own on a wide window. With fewer columns than groups, the
 * last column takes the remaining groups. The number of [panes] must not change between
 * recompositions.
 */
@Composable
fun AdaptivePanes(
    panes: List<@Composable () -> Unit>,
    columns: Int = LocalScreen.current.columns,
    weights: List<Float> = emptyList(),
    spacing: Dp = 8.dp,
    modifier: Modifier = Modifier,
) {
    val movable = panes.map { pane ->
        rememberMovable { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(spacing)) { pane() } }
    }
    if (columns <= 1) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).widthIn(max = 720.dp).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(spacing),
            ) {
                for (p in movable) p()
            }
        }
        return
    }
    val n = minOf(columns, panes.size)
    Row(modifier.fillMaxSize().padding(horizontal = 6.dp)) {
        for (c in 0 until n) {
            Column(
                Modifier.weight(weights.getOrElse(c) { 1f }).fillMaxHeight().verticalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(spacing),
            ) {
                for (i in if (c == n - 1) c until panes.size else c..c) movable[i]()
            }
        }
    }
}
