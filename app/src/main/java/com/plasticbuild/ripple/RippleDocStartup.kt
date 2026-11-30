package com.plasticbuild.ripple

/** Fixed, per-request debug milestones. No owner, URI, content, credential or error is retained. */
internal class RippleDocStartup(private val emit: (Event) -> Unit) {
    enum class Event {
        GATE_ACK, ENTRY_REQUESTED, ENTRY_HTML_FLUSHED, VISUAL_SCRIPT_FLUSHED,
        PLAN_JSON_FLUSHED, INPUT_BYTES_FLUSHED, VISUAL_STYLE_FLUSHED,
        PAGE_STARTED, PAGE_STOPPED_SUCCESS, PAGE_STOPPED_FAILURE,
        FIRST_COMPOSITE, FIRST_CONTENTFUL_PAINT, PAINT_STATUS_RESET, RETIRED,
    }
    private val seen = BooleanArray(Event.entries.size)
    private var retired = false

    /** At most fourteen fixed events; retirement is final even when an observer fails. */
    @Synchronized fun record(event: Event) {
        if (retired || seen[event.ordinal]) return
        seen[event.ordinal] = true
        if (event == Event.RETIRED) retired = true
        runCatching { emit(event) }
    }

    fun retire() = record(Event.RETIRED)
}
