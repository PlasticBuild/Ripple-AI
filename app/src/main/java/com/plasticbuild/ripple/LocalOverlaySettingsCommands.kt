package com.plasticbuild.ripple

import android.content.Context
import com.plasticbuild.ripple.data.ActionType
import com.plasticbuild.ripple.data.GestureType
import com.plasticbuild.ripple.data.OverlayConfigurationManager
import com.plasticbuild.ripple.data.OverlaySegment
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Locale

/** Exact direct-user commands only. This helper never interprets model output or raw preferences. */
internal object LocalOverlaySettingsCommands {
    private val activationActions = setOf(ActionType.CTS_AUTO, ActionType.CTS_LENS, ActionType.CTS_MULTI)
    private val write = Regex("^(?:please )?(?:set|change) overlay ([0-9]+) (.+?) to (.+?)[.!]?$", RegexOption.IGNORE_CASE)
    private val read = Regex("^(?:please )?(?:show|describe) overlay ([0-9]+)(?: settings)?[.!?]?$", RegexOption.IGNORE_CASE)
    private val fieldRead = Regex("^(?:what is|show) overlay ([0-9]+) (.+?)[.!?]?$", RegexOption.IGNORE_CASE)
    private val overlayRequest = Regex("^(?:please )?(?:set|change|show|describe|what is) overlay [0-9]+\\b", RegexOption.IGNORE_CASE)
    private val fields = mapOf(
        "x" to "x", "x position" to "x", "y" to "y", "y position" to "y",
        "width" to "width", "height" to "height", "position" to "position",
        "screen" to "screen", "target screen" to "screen",
        "orientation" to "orientation", "target orientation" to "orientation",
        "portrait bar width" to "portrait", "portrait toolbar width" to "portrait",
        "landscape bar width" to "landscape", "landscape toolbar width" to "landscape",
        "name" to "name", "gesture" to "gesture", "activation gesture" to "gesture",
    )
    private val gestures = mapOf(
        "long press" to GestureType.LONG_PRESS, "double tap" to GestureType.DOUBLE_TAP,
        "triple tap" to GestureType.TRIPLE_TAP, "swipe up" to GestureType.SWIPE_UP,
        "swipe down" to GestureType.SWIPE_DOWN, "swipe left" to GestureType.SWIPE_LEFT,
        "swipe right" to GestureType.SWIPE_RIGHT,
    )
    private fun normalized(value: String) = value.lowercase(Locale.ROOT).trim().replace(Regex("\\s+"), " ")
    private fun failure(detail: String) = "$detail No settings changed."
    private fun number(value: String, unit: String): Int? = Regex("([0-9]+)(?: $unit)?").matchEntire(value)?.groupValues?.get(1)?.toIntOrNull()
    private fun gestureName(gesture: GestureType) = gesture.name.lowercase(Locale.ROOT).replace('_', ' ')
    private fun screen(value: Int) = when (value) { 1 -> "outer"; 2 -> "inner"; else -> "both" }
    private fun orientation(value: Int) = when (value) { 1 -> "portrait"; 2 -> "landscape"; else -> "both" }

    suspend fun handle(context: Context, input: String): String? {
        if (input.length > 1000 || input.any { it == '\n' || it == '\r' || it == '`' || it == '"' }) return null
        val text = input.trim().replace(Regex("[ \\t]+"), " ")
        if (!overlayRequest.containsMatchIn(text)) return null
        if (Regex("\\b(don't|do not|never|example|pretend|then|and)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text))
            return failure("Use one direct overlay setting command at a time.")
        val change = write.matchEntire(text)
        val inspect = read.matchEntire(text)
        val inspectField = if (change == null && inspect == null) fieldRead.matchEntire(text) else null
        val match = change ?: inspect ?: inspectField ?: return failure("Try: Show overlay 1; or Set overlay 1 width to 200 px.")
        val number = match.groupValues[1].toIntOrNull() ?: return failure("Choose an existing overlay number.")
        val field = if (inspect != null) null else {
            fields[normalized(match.groupValues[2])]
                ?: return failure("Choose x position, y position, width, height, position, target screen, orientation, portrait bar width, landscape bar width, name, or activation gesture.")
        }
        currentCoroutineContext().ensureActive()
        val manager = OverlayConfigurationManager(context.applicationContext)
        val config = manager.getConfig()
        val index = number - 1
        val segment = config.segments.getOrNull(index)
            ?: return failure("Overlay $number does not exist. There are ${config.segments.size} overlays; numbers start at 1.")
        if (change == null) return describe(number, segment, field)
        val value = change.groupValues[3].trim()
        val next = update(context, segment, field!!, value)
        if (next.error != null) return failure(next.error)
        currentCoroutineContext().ensureActive()
        manager.saveConfig(config.copy(segments = config.segments.toMutableList().apply { set(index, next.segment!!) }))
        return describe(number, manager.getConfig().segments[index], field)
    }

    private data class Change(val segment: OverlaySegment? = null, val error: String? = null)
    private fun update(context: Context, original: OverlaySegment, field: String, raw: String): Change {
        val value = normalized(raw)
        var next = original
        when (field) {
            "screen" -> next = original.copy(targetScreen = when (value) {
                "both", "both screens" -> 0; "outer", "outer screen" -> 1; "inner", "inner screen" -> 2
                else -> return Change(error = "Screen must be both, outer, or inner.")
            })
            "orientation" -> next = original.copy(targetOrientation = when (value) {
                "both", "both orientations" -> 0; "portrait" -> 1; "landscape" -> 2
                else -> return Change(error = "Orientation must be both, portrait, or landscape.")
            })
            "portrait", "landscape" -> {
                val width = number(value, "dp")
                if (width == null || width !in OverlayBar.MIN_WIDTH..OverlayBar.MAX_WIDTH || width % 10 != 0)
                    return Change(error = "Bar width must be ${OverlayBar.MIN_WIDTH}–${OverlayBar.MAX_WIDTH} dp in steps of 10.")
                return Change(if (field == "portrait") original.copy(toolbarPortraitWidthDp = width) else original.copy(toolbarWidthDp = width))
            }
            "name" -> {
                if (raw.length > 120 || raw.any { it.isISOControl() }) return Change(error = "Use a name of 1–120 plain characters.")
                return Change(original.copy(customName = if (value in setOf("automatic", "default")) null else OverlayNames.normalized(raw)))
            }
            "gesture" -> {
                val desired = gestures[value] ?: return Change(error = "Choose ${gestures.keys.joinToString()}.")
                val occupied = original.gestures[desired]
                if (occupied != null && occupied != ActionType.NONE && occupied !in activationActions)
                    return Change(error = "${gestureName(desired)} already has another action. Change it in Overlay settings first.")
                val actions = original.gestures.values.filter { it in activationActions }.distinct()
                if (actions.size > 1) return Change(error = "This overlay has several different search actions. Choose which to change in Overlay settings.")
                val bindings = original.gestures.filterValues { it !in activationActions }.toMutableMap()
                bindings[desired] = actions.singleOrNull() ?: ActionType.CTS_AUTO
                return Change(original.copy(gestures = bindings))
            }
        }
        // Match the editor's target-display coordinate system and its accepted pixel ranges.
        val bounds = OverlayRules.targetSize(context, next.targetScreen, next.targetOrientation)
        val width = bounds[0].coerceAtLeast(10)
        val height = bounds[1].coerceAtLeast(10)
        val density = OverlayRules.targetDensity(context, next.targetScreen, next.targetOrientation)
        val ref = ActivationGeometry.rebase(next, width, height, density)
        if (field == "screen" || field == "orientation") return Change(ref)
        if (field == "position") {
            if (value != "bottom center") return Change(error = "Use bottom center, or set x position and y position separately in pixels.")
            return Change(ref.copy(xOffset = ((width - ref.width) / 2).coerceAtLeast(0), yOffset = (height - ref.height).coerceAtLeast(0)))
        }
        if (field == "height" && value.endsWith(" dp")) {
            val dp = number(value, "dp")
            if (dp == null || dp !in 10..100 || dp * density > height)
                return Change(error = "Height must be 10–100 dp for this overlay's target display.")
            return Change(ActivationGeometry.withHeight(ref,dp.toFloat(),width,height,density))
        }
        val valuePx = number(value, "px")
        val maximum = if (field == "x" || field == "width") width else height
        val minimum = if (field == "width" || field == "height") 10 else 0
        if (valuePx == null || valuePx !in minimum..maximum)
            return Change(error = "$field must be $minimum–$maximum px for this overlay's target display.")
        return Change(when (field) {
            "x" -> ref.copy(xOffset = valuePx); "y" -> ref.copy(yOffset = valuePx)
            "width" -> ref.copy(width = valuePx); "height" -> ActivationGeometry.withHeight(ref,valuePx / density,width,height,density)
            else -> return Change(error = "Unknown overlay setting.")
        })
    }

    private fun describe(number: Int, value: OverlaySegment, field: String?): String {
        val values = linkedMapOf(
            "name" to "Name: ${OverlayNames.title(value.customName, value.targetScreen, value.targetOrientation)}",
            "screen" to "Target screen: ${screen(value.targetScreen)}", "orientation" to "Orientation: ${orientation(value.targetOrientation)}",
            "width" to "Width: ${value.width} px", "height" to "Height: ${value.height} px",
            "x" to "X position: ${value.xOffset} px", "y" to "Y position: ${value.yOffset} px",
            "portrait" to "Portrait bar width: ${value.toolbarPortraitWidthDp} dp", "landscape" to "Landscape bar width: ${value.toolbarWidthDp} dp",
            "gesture" to "Activation gesture: ${value.gestures.filterValues { it in activationActions }.keys.joinToString { gestureName(it) }.ifBlank { "none" }}",
        )
        val details = if (field == "position") "X position: ${value.xOffset} px; Y position: ${value.yOffset} px"
            else field?.let(values::get) ?: values.values.joinToString("\n")
        return "Overlay $number — $details."
    }
}
