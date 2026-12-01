package com.plasticbuild.ripple

/** Stable stored identifiers are independent of labels and enum ordinals. */
internal enum class CaptureAction(val id: String, val label: String) {
    SMART_SCAN("smart_scan", "SmartScan"), COPY_TEXT("copy_text", "Copy text"),
    SCAN_QR("scan_qr", "Scan QR"), TRANSLATE("translate", "Translate"),
    FULLSCREEN("fullscreen", "Fullscreen"), INSPECT_TEXT("inspect_text", "Inspect text"),
    COPY_TABLE("copy_table", "Copy table"), FORMULA("formula", "Formula");
}

internal object CaptureActions {
    const val ORDER = "capture_action_order_v1"
    const val HIDDEN = "capture_action_hidden_v1"
    data class Configuration(val ordered: List<CaptureAction>, val hidden: Set<String>) {
        val visible get() = ordered.filter { it.id !in hidden }
        fun move(action: CaptureAction, delta: Int): Configuration {
            val from = ordered.indexOf(action)
            if (from < 0) return this
            val to = (from + delta).coerceIn(0, ordered.lastIndex)
            return copy(ordered = ordered.toMutableList().apply { removeAt(from); add(to, action) })
        }
        fun enable(action: CaptureAction, enabled: Boolean) = copy(hidden =
            if (enabled) hidden - action.id else hidden + action.id)
    }
    /** One projection for the held native frame and the interactive toolbar. Storage stays unchanged. */
    data class Toolbar(val actions: List<CaptureAction>, val showArrange: Boolean) {
        val visible: Boolean get() = actions.isNotEmpty() || showArrange
        fun layout(innerWidthDp: Float): ToolbarLayout {
            val width = innerWidthDp.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
            val arrangeWidth = if (showArrange) ARRANGE_WIDTH_DP.coerceAtMost(width) else 0f
            val viewport = (width - arrangeWidth).coerceAtLeast(0f)
            val slot = if (actions.isEmpty()) 0f else maxOf(MIN_ACTION_WIDTH_DP, viewport / actions.size)
            return ToolbarLayout(viewport, slot, arrangeWidth)
        }
    }
    data class ToolbarLayout(val actionViewportDp: Float, val actionWidthDp: Float, val arrangeWidthDp: Float)
    const val HORIZONTAL_PADDING_DP = 5f
    const val VERTICAL_PADDING_DP = 10f
    const val ACTION_HEIGHT_DP = 64f
    const val BAR_HEIGHT_DP = ACTION_HEIGHT_DP + VERTICAL_PADDING_DP * 2f
    const val MIN_ACTION_WIDTH_DP = 64f
    const val ARRANGE_WIDTH_DP = 48f
    const val LABEL_SIZE_SP = 11f

    fun toolbar(configuration: Configuration, manualControlsEnabled: Boolean): Toolbar = Toolbar(
        configuration.visible.filter { action -> manualControlsEnabled || action !in manualActions },
        showArrange = manualControlsEnabled,
    )
    private val manualActions = setOf(CaptureAction.INSPECT_TEXT, CaptureAction.COPY_TABLE, CaptureAction.FORMULA)

    fun decode(order: String?, hidden: Set<String>?): Configuration {
        val known = CaptureAction.entries.associateBy { it.id }
        val ordered = order.orEmpty().split(',').mapNotNull(known::get).distinct()
        return Configuration(ordered + CaptureAction.entries.filterNot { it in ordered },
            hidden.orEmpty().filter { it in known }.toSet())
    }
}
