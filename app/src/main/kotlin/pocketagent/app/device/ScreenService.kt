package pocketagent.app.device

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import pocketagent.tools.ToolException

/** Reads the screen and acts on it. It keeps nothing and does nothing unless a tool calls it. */
class ScreenService : AccessibilityService() {
    private var shown: List<AccessibilityNodeInfo> = emptyList()

    override fun onServiceConnected() { current = this }
    override fun onUnbind(intent: android.content.Intent?): Boolean { current = null; return super.onUnbind(intent) }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /** The visible elements, numbered, so the model can say which one to use. */
    fun describe(): String {
        val root = rootInActiveWindow ?: throw ToolException("The screen cannot be read right now. It may be locked or protected.")
        val found = ArrayList<AccessibilityNodeInfo>()
        val out = StringBuilder("App: ${root.packageName}\n")
        fun visit(n: AccessibilityNodeInfo) {
            if (!n.isVisibleToUser) return
            val label = (n.text ?: n.contentDescription ?: n.hintText)?.toString()?.trim().orEmpty()
            val useful = n.isClickable || n.isEditable || n.isScrollable || n.isCheckable
            if ((label.isNotEmpty() || useful) && found.size < 120) {
                val kind = when {
                    n.isPassword -> "password field"
                    n.isEditable -> "field"
                    n.isCheckable -> if (n.isChecked) "on" else "off"
                    n.isClickable -> "button"
                    n.isScrollable -> "list"
                    else -> "text"
                }
                out.append("[${found.size}] $kind ${if (n.isPassword) "" else label.take(160)}".trimEnd()).append('\n')
                found += n
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let(::visit)
        }
        visit(root)
        shown = found
        return out.toString().trimEnd()
    }

    private fun node(i: Int) = shown.getOrNull(i)?.takeIf { it.refresh() }
        ?: throw ToolException("Element $i is no longer there. Read the screen again.")

    suspend fun tap(i: Int) {
        val n = node(i)
        val target = generateSequence(n) { it.parent }.take(6).firstOrNull { it.isClickable }
        if (target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
        val r = Rect().also(n::getBoundsInScreen)
        gesture(Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }, 60)
    }

    fun type(i: Int, text: String) {
        val n = node(i)
        if (n.isPassword) throw ToolException("Password fields are left to the user.")
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        if (!n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) throw ToolException("This field does not accept text.")
    }

    suspend fun scroll(down: Boolean) {
        val m = resources.displayMetrics
        val x = m.widthPixels / 2f
        val (a, b) = if (down) 0.72f to 0.28f else 0.28f to 0.72f
        gesture(Path().apply { moveTo(x, m.heightPixels * a); lineTo(x, m.heightPixels * b) }, 300)
    }

    private suspend fun gesture(path: Path, ms: Long) {
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build()
        val ok = suspendCancellableCoroutine { c ->
            val started = dispatchGesture(g, object : GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { if (c.isActive) c.resume(true) }
                override fun onCancelled(d: GestureDescription?) { if (c.isActive) c.resume(false) }
            }, null)
            if (!started && c.isActive) c.resume(false)
        }
        if (!ok) throw ToolException("The gesture was interrupted.")
    }

    companion object {
        @Volatile var current: ScreenService? = null
            private set
    }
}
