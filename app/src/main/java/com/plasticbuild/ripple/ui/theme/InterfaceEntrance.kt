package com.plasticbuild.ripple.ui.theme

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import com.plasticbuild.ripple.LocalInterfaceAnimations
import com.plasticbuild.ripple.LocalInterfaceTheme
import com.plasticbuild.ripple.ThemeStyle

/** Finite draw-layer entrance. No layout/scroll changes or clock after settling. */
@Composable
fun Modifier.interfaceEntrance(identity: Any, delayMillis: Int = 0, enabled: Boolean = true): Modifier {
    val allowed = enabled && LocalInterfaceAnimations.current
    val style = LocalInterfaceTheme.current
    val duration = when { !allowed -> 0; style == ThemeStyle.GRAPHITE -> 160; style == ThemeStyle.PAPER -> 240; else -> 180 }
    var completed by rememberSaveable(identity) { mutableStateOf(false) }
    val progress = remember(identity) { Animatable(if(allowed&&!completed)0f else 1f) }
    LaunchedEffect(identity,allowed,style) {
        if(!allowed) { progress.snapTo(1f);completed=true }
        else if(!completed && progress.value<1f) {
            if(delayMillis>0)delay(delayMillis.coerceAtMost(180).toLong())
            progress.animateTo(1f,tween(duration,easing=FastOutSlowInEasing))
            completed=true
        }
    }
    return graphicsLayer {
        val value=if(allowed)progress.value else 1f
        alpha=.65f+.35f*value
        translationY=if(style==ThemeStyle.GRAPHITE)0f else 6.dp.toPx()*(1f-value)
    }
}

/**
 * Finite fade+zoom entrance for transient surfaces (dialogs, previews). Unlike
 * [interfaceEntrance] it is not identity-keyed: it runs on every composition,
 * which is what a freshly opened dialog needs. No clock after settling.
 */
@Composable
fun Modifier.dialogEntrance(enabled: Boolean = true): Modifier {
    val allowed = enabled && com.plasticbuild.ripple.rememberTransientAnimations()
    val style = LocalInterfaceTheme.current
    val duration = when { !allowed -> 0; style == ThemeStyle.GRAPHITE -> 160; style == ThemeStyle.PAPER -> 240; else -> 180 }
    val progress = remember { Animatable(if (allowed) 0f else 1f) }
    LaunchedEffect(allowed, style) {
        if (!allowed) progress.snapTo(1f) else progress.animateTo(1f, tween(duration, easing = FastOutSlowInEasing))
    }
    return graphicsLayer {
        val value = if (allowed) progress.value else 1f
        alpha = value
        val scale = .94f + .06f * value
        scaleX = scale
        scaleY = scale
    }
}
