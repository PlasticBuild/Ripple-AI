package com.plasticbuild.ripple.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.constrainHeight
import com.plasticbuild.ripple.LocalInterfaceAnimations

/** Presentation only: the caller supplies its existing guarded choices and composer controls.
 * No surface/border here: the expanded choices belong to the composer's one themed outline.
 */
@Composable
internal fun ComposerProviderPicker(modifier: Modifier = Modifier, expanded: Boolean,
    onDismiss: () -> Unit, controls: @Composable RowScope.() -> Unit,
    choices: @Composable ColumnScope.() -> Unit) {
    val motion = LocalInterfaceAnimations.current
    val metrics = LocalComposerOverlayMeasure.current
    val visibility = remember { MutableTransitionState(expanded) }.apply { targetState = expanded }
    val menuOpen = expanded || visibility.currentState || !visibility.isIdle
    val reportMenu = LocalComposerMenuVisibility.current
    SideEffect { reportMenu?.invoke(menuOpen) }
    DisposableEffect(reportMenu) { onDispose { reportMenu?.invoke(false) } }
    val choicesHeight = (LocalConfiguration.current.screenHeightDp.dp * .4f).coerceIn(96.dp, 320.dp)
    BackHandler(enabled = expanded, onBack = onDismiss)
    val policy = remember(metrics) { object : MeasurePolicy {
        override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
            val controls = measurables[1].measure(constraints.copy(minHeight = 0))
            val room = (constraints.maxHeight - controls.height).coerceAtLeast(0)
            val limit = (metrics?.choicesLimit ?: room).coerceIn(0, room)
            val menu = measurables[0].measure(constraints.copy(minHeight = 0, maxHeight = limit))
            metrics?.choicesHeight = menu.height
            return layout(constraints.constrainWidth(maxOf(menu.width, controls.width)),
                constraints.constrainHeight(menu.height + controls.height)) {
                menu.placeRelative(0, 0)
                controls.placeRelative(0, menu.height)
            }
        }
        // Parent composer can reserve/bound its collapsed body in the same pass.
        // Do not query the scrollable choices' unsupported intrinsic dimensions.
        override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int) =
            measurables[1].minIntrinsicHeight(width)
        override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int) =
            measurables[1].maxIntrinsicHeight(width)
    } }
    Layout(modifier = modifier, measurePolicy = policy, content = {
        Box {
            AnimatedVisibility(visibleState = visibility,
                enter = if (motion) expandVertically(tween(180), expandFrom = Alignment.Bottom) else EnterTransition.None,
                exit = if (motion) shrinkVertically(tween(160), shrinkTowards = Alignment.Bottom) else ExitTransition.None) {
                Column(Modifier.fillMaxWidth()) {
                    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                        Column(Modifier.fillMaxWidth().heightIn(max = choicesHeight)
                            .verticalScroll(rememberScrollState()).padding(vertical = 6.dp)
                            .testTag("composer-model-choices"), content = choices)
                    }
                    HorizontalDivider(Modifier.padding(horizontal = 12.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f))
                }
            }
        }
        CompositionLocalProvider(LocalComposerMenuOpen provides menuOpen) {
            Row(Modifier.fillMaxWidth().padding(6.dp).testTag("home-model-row"),
                verticalAlignment = Alignment.CenterVertically, content = controls)
        }
    })
}
