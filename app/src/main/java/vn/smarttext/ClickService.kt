package vn.smarttext

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button

class ClickService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: ClickService? = null
    }

    private var stopButton: Button? = null

    override fun onServiceConnected() {
        instance = this
        Live.accessibilityOn.value = true
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        // Scanning is driven by CaptureService at a controlled interval.
    }

    override fun onInterrupt() {}

    override fun onUnbind(i: Intent?): Boolean {
        hideStop()
        instance = null
        Live.accessibilityOn.value = false
        return false
    }

    override fun onDestroy() {
        hideStop()
        instance = null
        Live.accessibilityOn.value = false
        super.onDestroy()
    }

    val pkg: String?
        get() = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()

    fun showStop() {
        if (stopButton != null) return
        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#D93025"))
            cornerRadius = 48f
        }
        val density = resources.displayMetrics.density
        val padH = (16 * density).toInt()
        val padV = (10 * density).toInt()
        val b = Button(this).apply {
            text = "■ DỪNG"
            setTextColor(Color.WHITE)
            background = bg
            setPadding(padH, padV, padH, padV)
            setOnClickListener {
                stopService(Intent(context, CaptureService::class.java))
            }
        }
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            x = (8 * density).toInt()
        }
        runCatching {
            getSystemService(WindowManager::class.java).addView(b, p)
            stopButton = b
        }
    }

    fun hideStop() {
        stopButton?.let { view ->
            runCatching { getSystemService(WindowManager::class.java).removeView(view) }
        }
        stopButton = null
    }

    /** Prefers AccessibilityNodeInfo.ACTION_CLICK, with gesture tap as fallback. */
    fun click(x: Int, y: Int): String? {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        if (root.packageName?.toString() == packageName) return null

        var best: AccessibilityNodeInfo? = null
        var area = Long.MAX_VALUE
        var isSensitiveNode = false

        fun walk(n: AccessibilityNodeInfo) {
            val r = Rect().also { n.getBoundsInScreen(it) }
            if (n.isVisibleToUser && r.contains(x, y)) {
                if (n.isPassword) isSensitiveNode = true
                val a = r.width().toLong() * r.height()
                if (n.isClickable && n.isEnabled && a <= area) {
                    best = n
                    area = a
                }
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let(::walk)
            }
        }

        walk(root)
        if (isSensitiveNode) return null

        val screen = resources.displayMetrics.run { widthPixels.toLong() * heightPixels }
        if (area < screen / 3 && best?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
            return "node"
        }

        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        return if (dispatchGesture(gesture, null, null)) "tọa độ" else null
    }
}
