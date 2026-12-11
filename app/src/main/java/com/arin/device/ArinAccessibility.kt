package com.arin.device

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume

/**
 * Screen control (owner's request, 2026-12-09): with this turned on in Android's Accessibility settings, Arin can read
 * what's on the screen and tap, type, scroll and go back/home in any app — only when the owner asks it to do something.
 * It also shows a small floating "A" button: tap it to ask Arin about whatever is on the screen right now.
 */
class ArinAccessibility : AccessibilityService() {

    private var bubble: TextView? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        if (bubbleWanted(this)) showBubble()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        hideBubble()
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- reading the screen

    /** Visible items, numbered, so the model can say "tap 7". */
    private fun nodes(): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        val roots = runCatching { windows.mapNotNull { it.root } }.getOrDefault(emptyList()).ifEmpty { listOfNotNull(rootInActiveWindow) }
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40) return
            if (n.isVisibleToUser) {
                val label = label(n)
                if (label.isNotEmpty() || n.isClickable || n.isEditable || n.isScrollable) out += n
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        roots.forEach { walk(it, 0) }
        return out
    }

    private fun label(n: AccessibilityNodeInfo): String =
        listOfNotNull(n.text?.toString(), n.contentDescription?.toString(), n.hintText?.toString()?.let { "hint: $it" })
            .map { it.replace(Regex("\\s+"), " ").trim() }.filter { it.isNotEmpty() }.distinct().joinToString(" · ").take(120)

    fun readScreen(): String {
        val pkg = rootInActiveWindow?.packageName?.toString().orEmpty()
        val list = nodes()
        if (list.isEmpty()) return "The screen has nothing readable right now (it may be locked or showing a picture/game)."
        val sb = StringBuilder("App on screen: $pkg\nItems (number: text [what you can do]):\n")
        list.take(150).forEachIndexed { i, n ->
            val r = Rect().also { n.getBoundsInScreen(it) }
            val can = buildList {
                if (n.isClickable) add("tap"); if (n.isEditable) add("type"); if (n.isScrollable) add("scroll")
                if (n.isCheckable) add(if (n.isChecked) "checked" else "unchecked")
            }.joinToString(",")
            sb.append(i + 1).append(": ").append(label(n).ifEmpty { "(${n.className?.toString()?.substringAfterLast('.') ?: "item"})" })
            if (can.isNotEmpty()) sb.append(" [").append(can).append("]")
            sb.append(" @").append(r.centerX()).append(',').append(r.centerY()).append('\n')
        }
        lastList = list
        return sb.toString()
    }

    private var lastList: List<AccessibilityNodeInfo> = emptyList()

    private fun find(target: String): AccessibilityNodeInfo? {
        target.trim().toIntOrNull()?.let { idx -> lastList.getOrNull(idx - 1)?.let { return it } }
        val t = target.trim().lowercase()
        val all = nodes()
        return all.firstOrNull { label(it).lowercase() == t }
            ?: all.firstOrNull { label(it).lowercase().startsWith(t) }
            ?: all.firstOrNull { label(it).lowercase().contains(t) }
            ?: all.firstOrNull { it.viewIdResourceName?.lowercase()?.contains(t.replace(' ', '_')) == true }
    }

    private fun clickable(n: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var c: AccessibilityNodeInfo? = n
        while (c != null && !c.isClickable) c = c.parent
        return c ?: n
    }

    // ---------------------------------------------------------------- acting

    suspend fun tap(target: String): String {
        Regex("""^\s*(\d+)\s*,\s*(\d+)\s*$""").find(target)?.let { m ->
            return if (gesture(m.groupValues[1].toFloat(), m.groupValues[2].toFloat())) "Tapped at $target." else "Couldn't tap there."
        }
        val n = find(target) ?: return "Nothing called \"$target\" is on the screen. Read the screen again and pick an item."
        val c = clickable(n)
        if (c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return "Tapped \"${label(n).ifEmpty { target }}\"."
        val r = Rect().also { n.getBoundsInScreen(it) }
        return if (gesture(r.exactCenterX(), r.exactCenterY())) "Tapped \"${label(n).ifEmpty { target }}\"." else "Couldn't tap \"$target\"."
    }

    fun type(text: String, into: String?): String {
        val field = (into?.takeIf { it.isNotBlank() }?.let { find(it) })
            ?: rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: nodes().firstOrNull { it.isEditable }
            ?: return "There's no text box on the screen to type into."
        field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return if (field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) "Typed it." else "Couldn't type into that box."
    }

    suspend fun scroll(direction: String): String {
        val n = nodes().firstOrNull { it.isScrollable }
        val forward = direction.lowercase() in setOf("down", "forward", "next", "right")
        if (n != null && n.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
            return "Scrolled $direction."
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val (y1, y2) = if (forward) dm.heightPixels * 0.7f to dm.heightPixels * 0.3f else dm.heightPixels * 0.3f to dm.heightPixels * 0.7f
        return if (gesture(x, y1, x, y2, 350)) "Scrolled $direction." else "Couldn't scroll."
    }

    fun global(what: String): String {
        val action = when (what.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "recent apps" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "lock", "lock screen" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN else return "Locking needs Android 9."
            else -> return "Unknown button \"$what\"."
        }
        return if (performGlobalAction(action)) "Pressed $what." else "Couldn't press $what."
    }

    private suspend fun gesture(x1: Float, y1: Float, x2: Float = x1, y2: Float = y1, ms: Long = 60): Boolean =
        suspendCancellableCoroutine { cont ->
            val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
            val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build()
            val ok = dispatchGesture(g, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(true) }
                override fun onCancelled(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(false) }
            }, null)
            if (!ok && cont.isActive) cont.resume(false)
        }

    /** A picture of the screen (Android 11+), saved as PNG; null if not possible. */
    suspend fun screenshot(): File? {
        if (Build.VERSION.SDK_INT < 30) return null
        return suspendCancellableCoroutine { cont ->
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val bmp = runCatching { Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                    runCatching { result.hardwareBuffer.close() }
                    val f = bmp?.let { b ->
                        File(File(cacheDir, "screens").apply { mkdirs() }, "screen-${System.currentTimeMillis()}.png").also { out -> out.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                    }
                    if (cont.isActive) cont.resume(f)
                }
                override fun onFailure(errorCode: Int) { if (cont.isActive) cont.resume(null) }
            })
        }
    }

    // ---------------------------------------------------------------- floating "ask about my screen" button

    @SuppressLint("ClickableViewAccessibility")
    fun showBubble() {
        if (bubble != null) return
        val wm = getSystemService(WindowManager::class.java)
        val size = (52 * resources.displayMetrics.density).toInt()
        val v = TextView(this).apply {
            text = "A"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xE60F766E.toInt()) }
            alpha = 0.85f
            contentDescription = "Ask Arin about this screen"
        }
        val lp = WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START; x = resources.displayMetrics.widthPixels - size - 12; y = resources.displayMetrics.heightPixels / 3 }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > 12) moved = true
                    lp.x = startX + dx.toInt(); lp.y = startY + dy.toInt()
                    runCatching { wm.updateViewLayout(v, lp) }
                }
                MotionEvent.ACTION_UP -> if (!moved) askAboutScreen()
            }
            true
        }
        runCatching { wm.addView(v, lp); bubble = v }
    }

    fun hideBubble() {
        bubble?.let { b -> runCatching { getSystemService(WindowManager::class.java).removeView(b) } }
        bubble = null
    }

    /** The floating button: screenshot + the screen's text, opened in a new Arin chat ready to ask about. */
    private fun askAboutScreen() {
        val text = runCatching { readScreen() }.getOrDefault("")
        bubble?.visibility = android.view.View.INVISIBLE
        com.arin.ArinApp.scope.launch {
            kotlinx.coroutines.delay(150)
            val shot = runCatching { screenshot() }.getOrNull()
            bubble?.visibility = android.view.View.VISIBLE
            val notes = File(File(cacheDir, "screens").apply { mkdirs() }, "screen-${System.currentTimeMillis()}.txt").apply { writeText(text) }
            val uris = listOfNotNull(shot, notes).map {
                androidx.core.content.FileProvider.getUriForFile(this@ArinAccessibility, "$packageName.files", it)
            }
            val i = Intent(Intent.ACTION_SEND_MULTIPLE).setClass(this@ArinAccessibility, com.arin.MainActivity::class.java)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                .putExtra(Intent.EXTRA_TEXT, "What's on my screen? ")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            runCatching { startActivity(i) }
        }
    }

    companion object {
        @Volatile var instance: ArinAccessibility? = null
            private set
        fun on(): Boolean = instance != null
        private fun prefs(c: Context) = c.getSharedPreferences("arin-device", Context.MODE_PRIVATE)
        fun bubbleWanted(c: Context) = prefs(c).getBoolean("bubble", true)
        fun setBubble(c: Context, on: Boolean) {
            prefs(c).edit().putBoolean("bubble", on).apply()
            instance?.let { if (on) it.showBubble() else it.hideBubble() }
        }
    }
}
