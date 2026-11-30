package com.plasticbuild.ripple

import android.animation.ValueAnimator
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** One absolute draw clock for the haze and every capture control, never the transcript. */
internal class CaptureEffectViewport { var coordinates: LayoutCoordinates? = null }

internal class CaptureEffectFrame(val options: OverlayHazeOptions, val motionConfigured: Boolean,
    session: CaptureEffectSession?, private val enteredAt: Long, private val now: LongState,
    private val viewportReference: CaptureEffectViewport = CaptureEffectViewport()) {
    // Admission stays fixed even when a malformed future timestamp later becomes past.
    val session = session?.takeIf { it.startUptimeMillis in 1L..enteredAt }
    var viewport: LayoutCoordinates?
        get() = viewportReference.coordinates
        set(value) { viewportReference.coordinates = value }
    val expanding get() = motionConfigured && options.ripple && session != null
    val progress get() = if (expanding) session!!.progress(now.longValue, options.durationMillis) else 1f
    fun chromeRadius(width: Float, height: Float): Float {
        val p = progress
        return if (expanding && p < 1f) OverlayHazeGeometry.radius(width, height, p) else Float.POSITIVE_INFINITY
    }
    // Kept for draw-call compatibility; an idle overlay never owns an animation clock.
    val idlePhase get() = 0f
    val breathPhase get() = 0f
}

internal val LocalCaptureEffectFrame = staticCompositionLocalOf<CaptureEffectFrame?> { null }

@Composable
internal fun rememberCaptureEffectFrame(session: CaptureEffectSession?, active: Boolean, isAssistant: Boolean): CaptureEffectFrame {
    val context = LocalContext.current
    val options = rememberOverlayHazePreferences().options(isAssistant)
    val lifecycleMotion = LocalInterfaceAnimations.current
    val composeScale = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    val motionConfigured = OverlayHazeMotionPolicy.entranceAllowed(InterfaceAnimations.enabled(context),
        ValueAnimator.areAnimatorsEnabled() && Settings.Global.getFloat(context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f,
        context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true, composeScale)
    val clockMotion = OverlayHazeMotionPolicy.clockAllowed(motionConfigured, lifecycleMotion, active)
    val enteredAt = remember(session) { SystemClock.uptimeMillis() }
    // Decide once at entry: malformed/future timestamps must never start a delayed replay.
    val validSession = session?.takeIf { it.startUptimeMillis in 1L..enteredAt }
    val now = remember(session) { mutableLongStateOf(enteredAt) }
    val viewport = remember(session) { CaptureEffectViewport() }
    val frame = remember(options, motionConfigured, validSession, enteredAt) {
        CaptureEffectFrame(options, motionConfigured, validSession, enteredAt, now, viewport)
    }
    LaunchedEffect(clockMotion, session, options) {
        if (!options.needsClock(clockMotion, validSession != null)) return@LaunchedEffect
        while (currentCoroutineContext().isActive) {
            withFrameNanos { now.longValue = SystemClock.uptimeMillis() }
            if (validSession!!.progress(now.longValue, options.durationMillis) >= 1f) break
            delay(33L)
        }
    }
    return frame
}

/** Decorative only. The current owner supplies one session for assistant or CTS entrance. */
@Composable
internal fun OverlayHazeLayer(modifier: Modifier = Modifier, session: CaptureEffectSession? = null, active: Boolean = true,
    isAssistant: Boolean = false) {
    val context = LocalContext.current
    val appearance = LocalAppearance.current
    val style = LocalInterfaceTheme.current
    val configuration = android.content.res.Configuration(LocalConfiguration.current)
    val prefs = rememberOverlayHazePreferences()
    val frame = LocalCaptureEffectFrame.current ?: rememberCaptureEffectFrame(session, active, isAssistant)
    val renderer = remember(context, appearance, style, configuration, prefs.followAppColors, prefs.customEffectAccent,
        prefs.edgeIntensity, prefs.rippleIntensity, prefs.edgeBreathing) {
        OverlayHazeRenderer(context)
    }
    Box(modifier.onGloballyPositioned { frame.viewport = it }.clearAndSetSemantics { }.drawWithCache {
        renderer.resize(size.width, size.height)
        onDrawBehind {
            // Reads the shared clock only during drawing: no transcript recomposition.
            drawIntoCanvas { renderer.draw(it.nativeCanvas, frame.progress, frame.expanding,
                frame.idlePhase, frame.options.edgeLighting, frame.breathPhase) }
        }
    })
}
