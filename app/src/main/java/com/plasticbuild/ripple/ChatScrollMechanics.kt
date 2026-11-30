package com.plasticbuild.ripple

/** Follow an active reply only while the user remains attached to the transcript tail. */
internal object ChatScrollMechanics {
    data class Target(val index: Int, val offset: Int = 0)

    fun target(initialized: Boolean, following: Boolean, menuOpen: Boolean,
        searching: Boolean, scrolling: Boolean, messageCount: Int, busy: Boolean,
        completed: Boolean, canScrollForward: Boolean, autoFollow: Boolean = false,
        sentMessage: Boolean = false): Target? {
        if (messageCount <= 0 || menuOpen || searching || scrolling) return null
        // A fast first chunk/completion may already be tall when this jump measures.
        // Own Send targets its opening; initial history restoration has a separate tail target.
        if (!autoFollow) return when {
            sentMessage -> Target(messageCount - 1)
            !initialized && following -> Target(messageCount - 1, Int.MAX_VALUE)
            else -> null
        }
        if (!following) return null
        return if (!initialized || completed || busy && canScrollForward)
            Target(messageCount - 1, Int.MAX_VALUE) else null
    }

    /** UI-local receipt for accepted user turns; restoring history and assistant
     * updates never create a Send. Consuming a revision prevents later token/layout
     * changes from turning a one-off jump into continuous following. */
    class SentTurn(private var consumed: Int) {
        fun pending(revision: Int): Boolean = revision != consumed
        fun consume(revision: Int) { consumed = revision }
    }

    fun isUpward(verticalPixels: Float): Boolean = verticalPixels.isFinite() && verticalPixels > 0f

    /** A request changes public index/offset immediately; this capture belongs to the
     * still-rendered layout. Repeated requests before measure must retain its first anchor. */
    class QueuedFollow {
        private var renderedLayout: Any? = null
        private var anchor: Target? = null

        fun beforeRequest(layout: Any, index: Int, offset: Int) {
            if (layout !== renderedLayout || anchor == null) {
                renderedLayout = layout
                anchor = Target(index, offset)
            }
        }

        fun cancel(layout: Any): Target? {
            val restore = anchor.takeIf { layout === renderedLayout }
            renderedLayout = null
            anchor = null
            return restore
        }
    }

    /** Keep the assistant's button alongside the visible part of a long message. */
    fun jumpButtonOffset(itemOffset: Int, itemSize: Int, buttonSize: Int): Int =
        (-itemOffset.toLong()).coerceIn(0L, (itemSize.toLong() - buttonSize).coerceAtLeast(0L)).toInt()
}
