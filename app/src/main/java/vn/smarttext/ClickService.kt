package vn.smarttext

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class ClickResult(
    val succeeded: Boolean,
    val method: String?,
    val reason: String,
    val dispatchLatencyNs: Long
)

class ClickService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: ClickService? = null

        private const val GESTURE_TAP_DURATION_MS = 35L
        private const val GESTURE_TIMEOUT_MS = 450L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var stopButton: Button? = null
    private var regionOverlay: View? = null

    private val clickInProgress = AtomicBoolean(false)
    private val windowEventSeq = AtomicLong(0L)

    @Volatile
    private var cachedPackage: String? = null

    @Volatile
    var onScreenChanged: (() -> Unit)? = null

    val eventSequence: Long get() = windowEventSeq.get()

    override fun onServiceConnected() {
        instance = this
        Live.accessibilityOn.value = true
        cachedPackage = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (e == null) return
        val pkgName = e.packageName?.toString()
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !pkgName.isNullOrEmpty()) {
            cachedPackage = pkgName
        }
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            e.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            windowEventSeq.incrementAndGet()
            onScreenChanged?.invoke()
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(i: Intent?): Boolean {
        hideStop()
        hideRegionPicker()
        onScreenChanged = null
        instance = null
        Live.accessibilityOn.value = false
        return false
    }

    override fun onDestroy() {
        hideStop()
        hideRegionPicker()
        onScreenChanged = null
        instance = null
        Live.accessibilityOn.value = false
        super.onDestroy()
    }

    /** Reads the active foreground package quickly (falls back to cached event package if root is transient). */
    val pkg: String?
        get() {
            val root = runCatching { rootInActiveWindow }.getOrNull()
            if (root != null) {
                val p = root.packageName?.toString()
                safeRecycle(root)
                if (!p.isNullOrEmpty()) {
                    cachedPackage = p
                    return p
                }
            }
            return cachedPackage
        }

    fun showStop() {
        runOnMain {
            if (stopButton != null) return@runOnMain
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
                    Live.log("Dừng khẩn cấp từ nút nổi")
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
    }

    fun hideStop() {
        runOnMain {
            stopButton?.let { view ->
                runCatching { getSystemService(WindowManager::class.java).removeView(view) }
            }
            stopButton = null
        }
    }

    /**
     * Shows a translucent full-screen accessibility overlay allowing the user to drag
     * a custom OCR scan region directly over any app without needing SYSTEM_ALERT_WINDOW.
     */
    fun showRegionPicker(
        onSaved: (ScanRegion) -> Unit,
        onCancelled: () -> Unit = {}
    ) {
        runOnMain {
            hideRegionPicker()
            val wm = getSystemService(WindowManager::class.java)
            val density = resources.displayMetrics.density
            val root = FrameLayout(this)
            var selectedRect = RectF(0.1f, 0.25f, 0.9f, 0.75f)

            val drawView = object : View(this) {
                private val dimPaint = Paint().apply { color = Color.argb(120, 20, 10, 40) }
                private val clearPaint = Paint().apply {
                    color = Color.argb(40, 103, 80, 164)
                    style = Paint.Style.FILL
                }
                private val borderPaint = Paint().apply {
                    color = Color.parseColor("#B388FF")
                    style = Paint.Style.STROKE
                    strokeWidth = 3f * density
                    isAntiAlias = true
                }
                private var startX = 0f
                private var startY = 0f
                private var dragging = false

                override fun onDraw(canvas: Canvas) {
                    super.onDraw(canvas)
                    val w = width.toFloat().coerceAtLeast(1f)
                    val h = height.toFloat().coerceAtLeast(1f)
                    canvas.drawRect(0f, 0f, w, h, dimPaint)
                    val l = selectedRect.left * w
                    val t = selectedRect.top * h
                    val r = selectedRect.right * w
                    val b = selectedRect.bottom * h
                    canvas.drawRect(l, t, r, b, clearPaint)
                    canvas.drawRect(l, t, r, b, borderPaint)
                }

                override fun onTouchEvent(event: MotionEvent): Boolean {
                    val w = width.toFloat().coerceAtLeast(1f)
                    val h = height.toFloat().coerceAtLeast(1f)
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            startX = event.x.coerceIn(0f, w)
                            startY = event.y.coerceIn(0f, h)
                            dragging = true
                            return true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (dragging) {
                                val cx = event.x.coerceIn(0f, w)
                                val cy = event.y.coerceIn(0f, h)
                                val l = min(startX, cx) / w
                                val t = min(startY, cy) / h
                                val r = max(startX, cx) / w
                                val b = max(startY, cy) / h
                                if (abs(r - l) > 0.03f && abs(b - t) > 0.03f) {
                                    selectedRect = RectF(l, t, r, b)
                                    invalidate()
                                }
                            }
                            return true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            dragging = false
                            performClick()
                            return true
                        }
                    }
                    return super.onTouchEvent(event)
                }

                override fun performClick(): Boolean = super.performClick()
            }

            val bar = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (16 * density).toInt())
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#EE2D1B4E"))
                    cornerRadius = 24f
                }
            }
            val hint = TextView(this).apply {
                text = "Kéo để chọn vùng quét OCR"
                setTextColor(Color.WHITE)
                textSize = 15f
                gravity = Gravity.CENTER
            }
            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, (8 * density).toInt(), 0, 0)
            }
            val cancelBtn = Button(this).apply {
                text = "Hủy"
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#55FFFFFF"))
                    cornerRadius = 20f
                }
                setOnClickListener {
                    hideRegionPicker()
                    onCancelled()
                }
            }
            val saveBtn = Button(this).apply {
                text = "Lưu vùng"
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#6750A4"))
                    cornerRadius = 20f
                }
                setOnClickListener {
                    val region = ScanRegion(
                        id = "r_${System.currentTimeMillis()}",
                        name = "Vùng chọn tay",
                        left = selectedRect.left,
                        top = selectedRect.top,
                        right = selectedRect.right,
                        bottom = selectedRect.bottom,
                        enabled = true
                    ).normalized()
                    hideRegionPicker()
                    onSaved(region)
                }
            }
            btnRow.addView(cancelBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (12 * density).toInt() })
            btnRow.addView(saveBtn)
            bar.addView(hint)
            bar.addView(btnRow)

            root.addView(drawView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
            root.addView(bar, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = (56 * density).toInt() })

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            )

            runCatching {
                wm.addView(root, params)
                regionOverlay = root
                Live.regionPickerActive.value = true
            }
        }
    }

    fun hideRegionPicker() {
        runOnMain {
            regionOverlay?.let { view ->
                runCatching { getSystemService(WindowManager::class.java).removeView(view) }
            }
            regionOverlay = null
            Live.regionPickerActive.value = false
        }
    }

    /**
     * Validated, single-flight click execution pipeline.
     * 1. Verifies bounding box within real screen dimensions.
     * 2. Verifies current foreground package matches [expectedPackage] and is not self.
     * 3. Rejects if any password/sensitive node intersects the target region.
     * 4. Prefers AccessibilityNodeInfo.ACTION_CLICK on the smallest valid clickable node.
     * 5. Falls back to fast gesture tap and awaits actual GestureResultCallback completion.
     */
    suspend fun executeClick(
        targetRect: PixelRect,
        expectedPackage: String,
        screenWidth: Int,
        screenHeight: Int
    ): ClickResult {
        val startNs = SystemClock.elapsedRealtimeNanos()
        if (!targetRect.isValid ||
            targetRect.centerX !in 0 until screenWidth ||
            targetRect.centerY !in 0 until screenHeight
        ) {
            return ClickResult(false, null, "tọa độ ngoài màn hình", SystemClock.elapsedRealtimeNanos() - startNs)
        }

        if (!clickInProgress.compareAndSet(false, true)) {
            return ClickResult(false, null, "thao tác nhấn trước chưa xong", SystemClock.elapsedRealtimeNanos() - startNs)
        }

        try {
            val root = runCatching { rootInActiveWindow }.getOrNull()
                ?: return ClickResult(false, null, "không đọc được cửa sổ hiện tại", SystemClock.elapsedRealtimeNanos() - startNs)

            val activePkg = root.packageName?.toString()
            if (activePkg == packageName || activePkg != expectedPackage) {
                safeRecycle(root)
                return ClickResult(false, null, "ứng dụng đã chuyển", SystemClock.elapsedRealtimeNanos() - startNs)
            }

            val targetBox = Rect(targetRect.left, targetRect.top, targetRect.right, targetRect.bottom)
            val cx = targetRect.centerX
            val cy = targetRect.centerY
            val screenArea = screenWidth.toLong() * screenHeight.toLong()

            var bestNode: AccessibilityNodeInfo? = null
            var bestArea = Long.MAX_VALUE
            var isSensitiveNode = false

            fun walk(n: AccessibilityNodeInfo, isRoot: Boolean) {
                val r = Rect()
                n.getBoundsInScreen(r)
                val visible = n.isVisibleToUser
                val containsCenter = r.contains(cx, cy)
                val intersectsTarget = Rect.intersects(r, targetBox)

                if (visible && (containsCenter || intersectsTarget) && n.isPassword) {
                    isSensitiveNode = true
                }

                var claimedAsBest = false
                if (visible && containsCenter && n.isClickable && n.isEnabled) {
                    val a = r.width().toLong() * r.height().toLong()
                    if (a in 1..bestArea) {
                        bestNode?.let { safeRecycle(it) }
                        bestNode = n
                        bestArea = a
                        claimedAsBest = true
                    }
                }

                val childCount = n.childCount
                for (i in 0 until childCount) {
                    val child = n.getChild(i) ?: continue
                    walk(child, false)
                }

                if (!isRoot && !claimedAsBest) {
                    safeRecycle(n)
                }
            }

            walk(root, true)

            if (isSensitiveNode) {
                bestNode?.let { safeRecycle(it) }
                safeRecycle(root)
                return ClickResult(false, null, "trường nhạy cảm/mật khẩu", SystemClock.elapsedRealtimeNanos() - startNs)
            }

            val nodeToClick = bestNode
            val clickedNode = nodeToClick != null &&
                bestArea < screenArea / 3 &&
                nodeToClick.performAction(AccessibilityNodeInfo.ACTION_CLICK)

            nodeToClick?.let { safeRecycle(it) }
            safeRecycle(root)

            if (clickedNode) {
                return ClickResult(true, "node", "ok", SystemClock.elapsedRealtimeNanos() - startNs)
            }

            // Fallback to fast coordinate gesture tap with real completion verification.
            val gestureOk = dispatchTapVerified(cx.toFloat(), cy.toFloat())
            val elapsed = SystemClock.elapsedRealtimeNanos() - startNs
            return if (gestureOk) {
                ClickResult(true, "tọa độ", "ok", elapsed)
            } else {
                ClickResult(false, null, "cử chỉ bị hủy/quá giờ", elapsed)
            }
        } finally {
            clickInProgress.set(false)
        }
    }

    private suspend fun dispatchTapVerified(x: Float, y: Float): Boolean {
        val result = withTimeoutOrNull(GESTURE_TIMEOUT_MS) {
            suspendCancellableCoroutine<Boolean> { cont ->
                val path = Path().apply { moveTo(x, y) }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, GESTURE_TAP_DURATION_MS))
                    .build()

                val callback = object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }

                val dispatched = runCatching {
                    dispatchGesture(gesture, callback, mainHandler)
                }.getOrDefault(false)

                if (!dispatched && cont.isActive) {
                    cont.resume(false)
                }
            }
        }
        return result == true
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    @Suppress("DEPRECATION")
    private fun safeRecycle(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { node.recycle() }
        }
    }
}
