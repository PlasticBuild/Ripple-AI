package com.plasticbuild.ripple

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.relocation.BringIntoViewModifierNode
import androidx.compose.ui.relocation.bringIntoView
import androidx.compose.ui.unit.toSize

/** Native document focus must not move an already visible editor in the transcript. */
internal fun Modifier.inlineDocumentViewportBoundary(trace: InlineDocumentFocusTrace? = null): Modifier =
    then(InlineDocumentViewportElement(trace))
        .then(if (trace == null) Modifier else InlineDocumentFocusPositionElement(trace))

private data class InlineDocumentViewportElement(val trace: InlineDocumentFocusTrace?) : ModifierNodeElement<InlineDocumentViewportNode>() {
    override fun create() = InlineDocumentViewportNode(trace)
    override fun update(node: InlineDocumentViewportNode) { node.trace = trace }
    override fun InspectorInfo.inspectableProperties() { name = "inlineDocumentViewportBoundary" }
}

private class InlineDocumentViewportNode(var trace: InlineDocumentFocusTrace?) : Modifier.Node(), BringIntoViewModifierNode {
    override suspend fun bringIntoView(childCoordinates: LayoutCoordinates, boundsProvider: () -> Rect?) {
        if (!isAttached || !childCoordinates.isAttached || boundsProvider() == null) {
            trace?.unplacedRectangle()
            return
        }
        val coordinates = requireLayoutCoordinates()
        if (coordinates.size.width <= 0 || coordinates.size.height <= 0) return
        val visible = coordinates.boundsInWindow(clipBounds = true)
        val full = coordinates.boundsInWindow(clipBounds = false)
        trace?.viewport(visible, full)
        // Gecko owns page/caret scrolling inside this viewport. AndroidView's native rectangle
        // bridge must not use a document rectangle to reposition an already visible chat item.
        val fullyVisible = visible.left <= full.left + .5f && visible.top <= full.top + .5f &&
            visible.right >= full.right - .5f && visible.bottom >= full.bottom - .5f
        trace?.rectangle(fullyVisible)
        if (fullyVisible) return

        // A user scroll or IME resize can clip the viewport itself. Reveal that viewport through
        // the ordinary parent relocation path, retaining the native view's focus and input.
        bringIntoView {
            if (isAttached) requireLayoutCoordinates().size.toSize().toRect() else null
        }
    }
}

/** Only debug traces add a global-position observer; release keeps its ordinary viewport node. */
private data class InlineDocumentFocusPositionElement(val trace: InlineDocumentFocusTrace) :
    ModifierNodeElement<InlineDocumentFocusPositionNode>() {
    override fun create() = InlineDocumentFocusPositionNode(trace)
    override fun update(node: InlineDocumentFocusPositionNode) { node.trace = trace }
    override fun InspectorInfo.inspectableProperties() { name = "inlineDocumentFocusPositionTrace" }
}

private class InlineDocumentFocusPositionNode(var trace: InlineDocumentFocusTrace) : Modifier.Node(),
    GlobalPositionAwareModifierNode {
    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        trace.position(coordinates)
    }
}
