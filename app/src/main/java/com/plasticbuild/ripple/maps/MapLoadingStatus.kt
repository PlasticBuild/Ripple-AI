/* Ripple / Maps integration. GPL-3.0-or-later. */
package com.plasticbuild.ripple.maps

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.R

/** Static renderer status, shared with layout tests; no animation or progress estimate. */
@Composable
internal fun MapLoadingStatus(state: MapLoadState, modifier: Modifier = Modifier) {
    if (!state.pending) return
    Surface(modifier = modifier, shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = .94f)) {
        Text(stringResource(if (state.styleReady) R.string.ripple_maps_details_pending
            else R.string.ripple_maps_preparing), Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelSmall)
    }
}
