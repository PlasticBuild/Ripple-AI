/*
 *
 *  * Copyright (C) 2025 AKS-Labs (original author)
 *  *
 *  * This program is free software: you can redistribute it and/or modify
 *  * it under the terms of the GNU General Public License as published by
 *  * the Free Software Foundation, either version 3 of the License, or
 *  * (at your option) any later version.
 *  *
 *  * This program is distributed in the hope that it will be useful,
 *  * but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  * GNU General Public License for more details.
 *  *
 *  * You should have received a copy of the GNU General Public License
 *  * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 */

package com.plasticbuild.ripple.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Expanded-width home navigation: the same three pager destinations as the
 * compact bottom strip, presented as a start-edge rail. Selection follows the
 * pager's live drag position exactly like the strip's moving indicator.
 */
@Composable
internal fun HomeNavigationRail(homePager: PagerState, showNavigationLabels: Boolean,
    enabled: Boolean = true, onSelect: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        GlassPanel(Modifier.padding(start = 12.dp, top = 12.dp, bottom = 12.dp)
            .width(88.dp).fillMaxHeight(), radius = 18) {
            val cellHeight = if (showNavigationLabels) 68.dp else 56.dp
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Box {
                    Canvas(Modifier.matchParentSize()) {
                        val step = (cellHeight + 4.dp).toPx()
                        val position = (homePager.currentPage + homePager.currentPageOffsetFraction).coerceIn(0f, 2f)
                        drawRoundRect(colors.primaryContainer.copy(alpha = .85f),
                            Offset(4.dp.toPx(), position * step + 4.dp.toPx()),
                            Size(size.width - 8.dp.toPx(), cellHeight.toPx()), CornerRadius(14.dp.toPx()))
                    }
                    Column(Modifier.padding(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        HOME_DESTINATIONS.forEach { destination ->
                            val selected = homePager.currentPage == destination.page
                            Column(Modifier.fillMaxWidth().height(cellHeight).clip(RoundedCornerShape(14.dp))
                                .semantics {
                                    this.selected = selected
                                    if (!showNavigationLabels) contentDescription = destination.label
                                }
                                .clickable(enabled = enabled) { onSelect(destination.page) }
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center) {
                                Icon(destination.icon, null, Modifier.size(20.dp),
                                    tint = if (selected) colors.onPrimaryContainer else colors.onSurface)
                                if (showNavigationLabels) {
                                    Spacer(Modifier.height(2.dp))
                                    Text(destination.label,
                                        color = if (selected) colors.onPrimaryContainer else colors.onSurface,
                                        style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
