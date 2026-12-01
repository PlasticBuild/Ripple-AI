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

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** One home pager destination shared by the compact tab strip and the expanded rail. */
internal data class HomeDestination(val page: Int, val label: String, val icon: ImageVector)

internal val HOME_DESTINATIONS = listOf(
    HomeDestination(0, "History", Icons.Default.History),
    HomeDestination(1, "Chat", Icons.AutoMirrored.Filled.Chat),
    HomeDestination(2, "Snapshots", Icons.Default.PhotoLibrary)
)

/** Expanded widths replace the bottom tab strip with a start-edge rail; compact is unchanged. */
internal val HOME_NAVIGATION_RAIL_MIN_WIDTH = 840.dp
internal fun homeNavigationUsesRail(maxWidth: Dp): Boolean = maxWidth >= HOME_NAVIGATION_RAIL_MIN_WIDTH
