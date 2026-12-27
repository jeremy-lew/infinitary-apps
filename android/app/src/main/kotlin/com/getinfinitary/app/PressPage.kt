package com.getinfinitary.app

import android.content.Context
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.viewinterop.AndroidView

/**
 * The holder of a page that takes focus as it is pressed ([PressWebView]): a card's body or a panel's page. On a touch
 * screen focus leaves the page only for what the person presses ([focusLeavesPageOnPress]), and a page that holds focus
 * as its holder leaves gives it up before Compose takes the page out of the window.
 *
 * Android asks a window to focus again as it removes the view that holds focus, and Compose removes a view while it
 * applies a frame's changes. Compose 1.13 answers with a search that has Home's row measure its pages at once, in the
 * middle of those changes. That measure can take over a page whose own changes from the same frame wait to be applied, and
 * Compose then ends the app with "pending composition has not been applied" (INF-20101).
 */
@Composable
internal fun <V : View> PressPage(modifier: Modifier, factory: (Context) -> V, update: (V) -> Unit, onRelease: (V) -> Unit) {
    val inputMode = LocalInputModeManager.current
    val held = remember { HeldPage() }
    // The layout around the page, not the page's own modifier, lets go: Compose detaches a layout's modifiers before its
    // children, but takes a hosted view out of the window before it detaches that view's modifiers.
    Box(modifier.then(LetsGoOfFocusElement(held)), propagateMinConstraints = true) {
        AndroidView(
            modifier = Modifier.focusLeavesPageOnPress(inputMode),
            factory = { context -> factory(context).also { held.view = it } },
            update = update,
            onRelease = onRelease,
        )
    }
}

private class HeldPage {
    var view: View? = null
}

private data class LetsGoOfFocusElement(val held: HeldPage) : ModifierNodeElement<LetsGoOfFocusNode>() {
    override fun create() = LetsGoOfFocusNode(held)

    override fun update(node: LetsGoOfFocusNode) {
        node.held = held
    }
}

private class LetsGoOfFocusNode(var held: HeldPage) : Modifier.Node() {
    override fun onDetach() {
        held.view?.letGoOfFocus()
    }
}

/** Leaves the view's window with nothing focused, and on a hardware keyboard moves on to the next control a moment later. */
private fun View.letGoOfFocus() {
    val focused = findFocus() ?: return
    val window = focused.rootView as? ViewGroup ?: return
    val place = Rect().also { focused.getDrawingRect(it); window.offsetDescendantRectToMyCoords(focused, it) }
    // Outside touch mode, clearing focus has Android ask the window for it at once, the very search to keep out of this
    // frame, so the window refuses until the focus is gone.
    val refusal = window.descendantFocusability
    window.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
    focused.clearFocus()
    window.descendantFocusability = refusal
    // Posted, so the search runs once the frame's changes are applied.
    if (!window.isInTouchMode) window.post { if (window.findFocus() == null) window.requestFocus(View.FOCUS_DOWN, place) }
}
