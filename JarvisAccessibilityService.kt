package com.erictech.jarvis.android.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Phone control. Works only after the user turns this service on in Android's Accessibility settings.
 * It reads the visible UI tree, taps, scrolls, types into non-password fields, performs Back/Home/Recents, and shows
 * the yes/no box for risky steps (an accessibility overlay: no extra "draw over apps" permission needed).
 */
class JarvisAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var instance: JarvisAccessibilityService? = null
        fun enabled() = instance != null
    }

    override fun onServiceConnected() { instance = this }
    override fun onUnbind(intent: Intent?): Boolean { instance = null; return super.onUnbind(intent) }
    override fun onDestroy() { instance = null; super.onDestroy() }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /** Full screen size including the navigation bar: gesture and bounds coordinates use it. */
    private fun realMetrics(): android.util.DisplayMetrics {
        val dm = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        return dm
    }

    // ------------------------------------------------------------ reading
    fun currentPackage(): String? = rootInActiveWindow?.packageName?.toString()

    private fun label(n: AccessibilityNodeInfo): String {
        if (n.isPassword) return "[password field]"
        val t = n.text?.toString()?.takeIf { it.isNotBlank() }
        val d = n.contentDescription?.toString()?.takeIf { it.isNotBlank() }
        return (t ?: d ?: n.hintText?.toString() ?: "").replace('\n', ' ').take(120)
    }

    private fun walk(root: AccessibilityNodeInfo?, visit: (AccessibilityNodeInfo) -> Unit) {
        if (root == null) return
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var seen = 0
        while (stack.isNotEmpty() && seen < 1500) {
            val n = stack.removeLast()
            seen++
            visit(n)
            for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { stack.addLast(it) }
        }
    }

    /** What is on screen, as text for the model. Coordinates are 0-1000 of the screen width and height. */
    fun describeScreen(maxNodes: Int = 120): String {
        val root = rootInActiveWindow ?: return "I can't read this screen right now (no active window)."
        val dm = realMetrics()
        val out = StringBuilder("App: ${root.packageName}\n")
        var count = 0
        val r = Rect()
        walk(root) { n ->
            if (count >= maxNodes || !n.isVisibleToUser) return@walk
            val text = label(n)
            val interactive = n.isClickable || n.isEditable || n.isScrollable || n.isCheckable
            if (text.isEmpty() && !interactive) return@walk
            if (text.isEmpty() && n.isScrollable) { out.append("- (scrollable area)\n"); count++; return@walk }
            if (text.isEmpty()) return@walk
            n.getBoundsInScreen(r)
            val kind = n.className?.toString()?.substringAfterLast('.') ?: "View"
            val flags = buildList {
                if (n.isClickable) add("tap")
                if (n.isEditable) add("edit")
                if (n.isScrollable) add("scroll")
                if (n.isChecked) add("checked")
                if (n.isFocused) add("focused")
            }.joinToString(",")
            out.append("- $kind \"$text\"")
            if (flags.isNotEmpty()) out.append(" [$flags]")
            out.append(" @${r.centerX() * 1000 / dm.widthPixels},${r.centerY() * 1000 / dm.heightPixels}\n")
            count++
        }
        if (count == 0) out.append("(nothing readable: the app may block accessibility, e.g. a secure screen or a game)\n")
        return out.toString()
    }

    // ------------------------------------------------------------ finding and acting
    private fun findByLabel(wanted: String): AccessibilityNodeInfo? {
        val w = wanted.trim().lowercase()
        if (w.isEmpty()) return null
        var exact: AccessibilityNodeInfo? = null
        var partial: AccessibilityNodeInfo? = null
        walk(rootInActiveWindow) { n ->
            if (!n.isVisibleToUser || n.isPassword) return@walk
            val l = label(n).lowercase()
            if (l.isEmpty()) return@walk
            if (l == w && (exact == null || n.isClickable)) exact = n
            else if (l.contains(w) && (partial == null || (n.isClickable && !partial!!.isClickable))) partial = n
        }
        return exact ?: partial
    }

    /** Label of the thing a tap would hit, for the safety check. */
    fun labelFor(wanted: String): String? = findByLabel(wanted)?.let { label(it) }

    suspend fun tapLabel(wanted: String): Boolean {
        val node = findByLabel(wanted) ?: return false
        var a: AccessibilityNodeInfo? = node
        var hops = 0
        while (a != null && hops < 6) {
            if (a.isClickable && a.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            a = a.parent
            hops++
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        val dm = realMetrics()
        return tapAt(r.centerX() * 1000f / dm.widthPixels, r.centerY() * 1000f / dm.heightPixels)
    }

    /** x and y are 0-1000 of the screen. */
    suspend fun tapAt(x: Float, y: Float): Boolean {
        val dm = realMetrics()
        val p = Path().apply { moveTo(x / 1000f * dm.widthPixels, y / 1000f * dm.heightPixels) }
        return gesture(p, 60)
    }

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        val dm = realMetrics()
        val p = Path().apply {
            moveTo(x1 / 1000f * dm.widthPixels, y1 / 1000f * dm.heightPixels)
            lineTo(x2 / 1000f * dm.widthPixels, y2 / 1000f * dm.heightPixels)
        }
        return gesture(p, 350)
    }

    private suspend fun gesture(path: Path, durationMs: Long): Boolean = suspendCancellableCoroutine { cont ->
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
        val started = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { if (cont.isActive) cont.resume(true) }
            override fun onCancelled(d: GestureDescription?) { if (cont.isActive) cont.resume(false) }
        }, null)
        if (!started && cont.isActive) cont.resume(false)
    }

    suspend fun scroll(direction: String): Boolean {
        val forward = direction == "down" || direction == "right"
        var target: AccessibilityNodeInfo? = null
        var best = 0
        val r = Rect()
        walk(rootInActiveWindow) { n ->
            if (n.isScrollable && n.isVisibleToUser) {
                n.getBoundsInScreen(r)
                val area = r.width() * r.height()
                if (area > best) { best = area; target = n }
            }
        }
        val t = target
        if (t != null && t.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) return true
        return when (direction) {
            "down" -> swipe(500f, 750f, 500f, 250f)
            "up" -> swipe(500f, 250f, 500f, 750f)
            "right" -> swipe(800f, 500f, 200f, 500f)
            else -> swipe(200f, 500f, 800f, 500f)
        }
    }

    fun focusedOrFirstEditable(): AccessibilityNodeInfo? {
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { if (it.isEditable) return it }
        var found: AccessibilityNodeInfo? = null
        walk(rootInActiveWindow) { n -> if (found == null && n.isEditable && n.isVisibleToUser) found = n }
        return found
    }

    /** Appends [text] to the field (or replaces its content). Returns false if there is no editable field. */
    fun typeInto(node: AccessibilityNodeInfo, text: String, replace: Boolean): Boolean {
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val existing = if (replace || node.isShowingHintText) "" else node.text?.toString() ?: ""
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, existing + text) }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun global(key: String): Boolean = when (key) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        else -> false
    }

    // ------------------------------------------------------------ the yes/no box
    /** Shows a question over whatever app is open; true only if the user taps Yes within a minute. */
    suspend fun askUser(question: String): Boolean {
        val answer = CompletableDeferred<Boolean>()
        var view: View? = null
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        withContext(Dispatchers.Main) {
            val box = LinearLayout(this@JarvisAccessibilityService).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#F2081525"))
                setPadding(40, 32, 40, 32)
            }
            box.addView(TextView(this@JarvisAccessibilityService).apply {
                text = "Jarvis asks:\n$question"; setTextColor(Color.WHITE); textSize = 17f
            })
            val row = LinearLayout(this@JarvisAccessibilityService).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 24, 0, 0) }
            val no = Button(this@JarvisAccessibilityService).apply { text = "No"; setOnClickListener { answer.complete(false) } }
            val yes = Button(this@JarvisAccessibilityService).apply { text = "Yes, do it"; setOnClickListener { answer.complete(true) } }
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            row.addView(no, lp); row.addView(yes, lp)
            box.addView(row)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT,
            ).apply { gravity = Gravity.BOTTOM }
            try { wm.addView(box, params); view = box } catch (e: Exception) { answer.complete(false) }
        }
        val result = withTimeoutOrNull(60_000) { answer.await() } ?: false
        withContext(Dispatchers.Main) { view?.let { try { wm.removeView(it) } catch (e: Exception) {} } }
        return result
    }
}
