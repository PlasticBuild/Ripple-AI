package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.RetentionChoices
import kotlin.math.abs
import kotlin.math.roundToInt

/** Same ordered stops as snapshot retention, with no endpoint labels or caption. */
@Composable
internal fun RetentionSlider(title: String, days: Int, saving: Boolean, enabled: Boolean = true,
    allowOff: Boolean = true, select: (Int) -> Unit) {
    val stops = if (allowOff) RetentionChoices.stops else RetentionChoices.days + RetentionChoices.FOREVER
    val savedValue = if (saving || !allowOff) days else RetentionChoices.OFF
    val savedIndex = stops.indexOf(savedValue).takeIf { it >= 0 }
        ?: stops.indices.filter { stops[it] > 0 }.minBy { abs(stops[it] - days) }
    var index by rememberSaveable(savedValue) { mutableIntStateOf(savedIndex) }
    val label = RetentionChoices.label(stops[index.coerceIn(stops.indices)])
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(label, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
        Slider(value = index.toFloat(), onValueChange = { index = it.roundToInt() },
            onValueChangeFinished = {
                val selected = stops[index.coerceIn(stops.indices)]
                index = savedIndex // A destructive change can still be awaiting confirmation.
                if (selected != savedValue) select(selected)
            }, valueRange = 0f..stops.lastIndex.toFloat(), steps = stops.size - 2, enabled = enabled,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = title; stateDescription = label })
    }
}
