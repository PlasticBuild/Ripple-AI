/* Copyright (C) 2026 PlasticBuild. GPL-3.0-or-later. */
package com.plasticbuild.ripple.ui

import androidx.compose.foundation.gestures.TargetedFlingBehavior
import androidx.compose.foundation.gestures.snapping.SnapLayoutInfoProvider
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * The external tab strip shares the pager's scrolling state, but never the
 * body's private pointer history. PagerDefaults uses that history to choose
 * its snap direction; it can still describe an earlier, opposite body swipe.
 */
@Composable
internal fun rememberHomeTabFlingBehavior(pager: PagerState): TargetedFlingBehavior {
    val velocityThreshold = with(LocalDensity.current) { 400.dp.toPx() }
    val provider = remember(pager, velocityThreshold) {
        object : SnapLayoutInfoProvider {
            override fun calculateApproachOffset(velocity: Float, decayOffset: Float) = 0f

            override fun calculateSnapOffset(velocity: Float): Float {
                val stride = pager.layoutInfo.pageSize + pager.layoutInfo.pageSpacing
                if (stride <= 0 || pager.pageCount <= 0) return 0f
                val position = pager.currentPage + pager.currentPageOffsetFraction
                if (!position.isFinite() || !velocity.isFinite()) return 0f
                // Slow release settles to the nearest page. A fling chooses the
                // next bound in its actual direction, even from an exact snap.
                val destination = when {
                    abs(velocity) < velocityThreshold -> pager.currentPage
                    velocity > 0f -> floor(position + .0001f).toInt() + 1
                    else -> ceil(position - .0001f).toInt() - 1
                }.coerceIn(0, pager.pageCount - 1)
                return (destination - position) * stride
            }
        }
    }
    return rememberSnapFlingBehavior(provider)
}
