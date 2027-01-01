package com.aardapeker.forklog

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.lang.ref.WeakReference

/**
 * Phase 3: taps, swipes, system buttons and typing sent from the PC.
 * It reads no screen content and logs nothing; it only acts on commands that ForklogService passes on
 * while the screen is being shared. The user turns it on in Settings → Accessibility.
 */
class ForklogControl : AccessibilityService() {
    override fun onServiceConnected() {
        instance = WeakReference(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {} // not used: no reading of other apps
    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance?.get() === this) instance = null
        super.onDestroy()
    }

    /** The phone's real screen size right now (it changes when the phone rotates). */
    fun screenSize(): Pair<Int, Int> =
        getSystemService(WindowManager::class.java)!!.currentWindowMetrics.bounds.let { it.width() to it.height() }

    fun tap(x: Float, y: Float, ms: Long = 40) = stroke(Path().apply { moveTo(x, y) }, ms)

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long) =
        stroke(Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, ms.coerceIn(50, 2000))

    private fun stroke(path: Path, ms: Long) {
        dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build(), null, null)
    }

    fun key(name: String) {
        when (name) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "enter" -> enter()
            "backspace" -> edit { text, start, end ->
                if (start != end) text.removeRange(start, end) to start
                else if (start == 0) text to 0
                else {
                    val from = text.offsetByCodePoints(start, -1) // whole emoji / surrogate pairs
                    text.removeRange(from, start) to from
                }
            }
            else -> throw ForklogError("bad_request", "Unknown key")
        }
    }

    /** Types by setting the field's text (Unicode, so ş ğ ı İ ö ç ü and emoji work), not by faking key presses. */
    fun type(s: String) = edit { text, start, end -> (text.substring(0, start) + s + text.substring(end)) to start + s.length }

    private fun enter() {
        val node = field()
        val ime = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER
        if (node.actionList.any { it.id == ime.id }) node.performAction(ime.id) else type("\n")
    }

    /** Applies [change] (text, selection start, end) → (new text, new cursor) to the focused text field. */
    private fun edit(change: (String, Int, Int) -> Pair<String, Int>) {
        val node = field()
        val text = if (node.isShowingHintText) "" else node.text?.toString() ?: ""
        var start = node.textSelectionStart
        var end = node.textSelectionEnd
        if (start < 0 || end < 0 || start > text.length || end > text.length) { start = text.length; end = text.length }
        if (start > end) start = end.also { end = start }
        val (newText, cursor) = change(text, start, end)
        val ok = node.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText) },
        )
        if (!ok) throw ForklogError("no_field", "This field doesn't accept typing from the PC")
        node.performAction(
            AccessibilityNodeInfo.ACTION_SET_SELECTION,
            Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
            },
        )
    }

    private fun field(): AccessibilityNodeInfo {
        val node = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (node == null || !node.isEditable) throw ForklogError("no_field", "Click a text field on the phone first")
        return node
    }

    companion object {
        @Volatile private var instance: WeakReference<ForklogControl>? = null

        /** The running service, or an error telling the user to switch it on. */
        fun get(): ForklogControl = instance?.get()
            ?: throw ForklogError("needs_accessibility", "Turn on control on the phone: Settings → Accessibility → Forklog control")

        val enabled get() = instance?.get() != null
    }
}
