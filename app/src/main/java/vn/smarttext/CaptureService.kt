package vn.smarttext

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import androidx.core.content.IntentCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

private val BLOCKED_APPS = Regex(
    "permissioncontroller|packageinstaller|systemui|com\\.android\\.settings|com\\.android\\.vending|bank|momo|zalopay|vnpay|vietcombank|techcombank|mb\\.bank|bidv|agribank",
    RegexOption.IGNORE_CASE
)

private val SENSITIVE_TEXT = Regex(
    "thanh toán|chuyển tiền|mua ngay|đặt hàng|otp|checkout|payment|pay now|purchase|buy now|xóa tài khoản|delete account",
    RegexOption.IGNORE_CASE
)

class CaptureService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private val ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        val data: Intent? = i?.let { IntentCompat.getParcelableExtra(it, "data", Intent::class.java) }
        if (i?.action == "STOP" || (data == null && projection == null)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null || data == null) return START_NOT_STICKY

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("run", "SmartText Tự động", NotificationManager.IMPORTANCE_LOW)
        )
        val stopPending = PendingIntent.getService(
            this,
            0,
            Intent(this, javaClass).setAction("STOP"),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, "run")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setContentTitle("SmartText đang quét màn hình")
            .setContentText("Nhấn DỪNG để ngắt tự động ngay lập tức")
            .addAction(Notification.Action.Builder(null, "DỪNG", stopPending).build())
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notification)
        }

        val mpMgr = getSystemService(MediaProjectionManager::class.java)
        projection = mpMgr.getMediaProjection(i.getIntExtra("code", 0), data)
        val proj = projection ?: run {
            Live.log("Không thể khởi tạo MediaProjection")
            stopSelf()
            return START_NOT_STICKY
        }

        // Android 14+ requires registering a callback before createVirtualDisplay.
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Live.log("Phiên chụp màn hình đã dừng")
                stopSelf()
            }
        }, Handler(mainLooper))

        Live.running.value = true
        Live.log("Bắt đầu quét màn hình")

        scope.launch {
            try {
                runLoop()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Live.log("Lỗi: ${e.message ?: e.javaClass.simpleName}")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun resize(): Boolean {
        val disp = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?: return false
        @Suppress("DEPRECATION")
        val m = DisplayMetrics().also { disp.getRealMetrics(it) }
        if (m.widthPixels <= 0 || m.heightPixels <= 0) return false
        if (reader?.width == m.widthPixels && reader?.height == m.heightPixels) return true

        val r = ImageReader.newInstance(m.widthPixels, m.heightPixels, PixelFormat.RGBA_8888, 2)
        val proj = projection ?: run { r.close(); return false }
        display?.apply {
            resize(r.width, r.height, m.densityDpi)
            setSurface(r.surface)
        } ?: run {
            display = proj.createVirtualDisplay(
                "scan",
                r.width,
                r.height,
                m.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                r.surface,
                null,
                null
            )
        }
        reader?.close()
        reader = r
        return true
    }

    /** Returns null when there is no new frame (screen has not changed). */
    private fun grab(): Bitmap? = reader?.acquireLatestImage()?.use { img ->
        val p = img.planes[0]
        p.buffer.rewind()
        val full = Bitmap.createBitmap(
            p.rowStride / p.pixelStride,
            img.height,
            Bitmap.Config.ARGB_8888
        )
        full.copyPixelsFromBuffer(p.buffer)
        Bitmap.createBitmap(full, 0, 0, img.width, img.height).also {
            if (it !== full) full.recycle()
        }
    }

    private fun sig(b: Bitmap, l: Int, t: Int, r: Int, btm: Int, step: Int): Int {
        var h = 1
        val maxY = minOf(btm, b.height)
        val maxX = minOf(r, b.width)
        val minY = maxOf(t, 0)
        val minX = maxOf(l, 0)
        for (y in minY until maxY step step) {
            for (x in minX until maxX step step) {
                h = 31 * h + b.getPixel(x, y)
            }
        }
        return h
    }

    private suspend fun runLoop() {
        val c = loadConfig()
        val gate = Gate(c.max, c.cooldown, c.preventRepeat)
        var previousHash = 0

        while (true) {
            delay(c.interval)
            val svc = ClickService.instance ?: run {
                Live.log("Trợ năng đã tắt — dừng quét")
                stopSelf()
                return
            }
            svc.showStop()
            if (!resize()) continue

            val bmp = grab() ?: continue
            try {
                // Skip top status bar (~6%) so clock/battery changes don't trigger OCR.
                val hash = sig(bmp, 0, bmp.height / 16, bmp.width, bmp.height, 24)
                val app = svc.pkg
                if (hash == previousHash || app == null || app == packageName) continue
                previousHash = hash

                val result = ocr.process(InputImage.fromBitmap(bmp, 0)).await()
                val lines = result.textBlocks.flatMap { it.lines }.map { line ->
                    line.elements.mapNotNull { e ->
                        e.boundingBox?.let {
                            Word(e.text, it.left, it.top, it.right, it.bottom, e.confidence)
                        }
                    }
                }.filter { it.isNotEmpty() }

                val enabledTargets = c.targets.filter { it.on && it.text.isNotBlank() }
                val found = enabledTargets.associate { target ->
                    target.text to find(
                        lines = lines,
                        target = target.text,
                        mode = c.mode,
                        threshold = c.threshold.toDouble(),
                        ignoreCase = c.ignoreCase,
                        ignorePunct = c.ignorePunct
                    )
                }.filterValues { it.isNotEmpty() }

                val matchedLineMap = mutableMapOf<List<Word>, String>()
                found.forEach { (targetText, hits) ->
                    hits.forEach { hit ->
                        val ownerLine = lines.firstOrNull { l -> l.any { it in hit.words } }
                        if (ownerLine != null && ownerLine !in matchedLineMap) {
                            matchedLineMap[ownerLine] = targetText
                        }
                    }
                }

                Live.ocr.value = lines.map { l ->
                    OcrLineItem(
                        text = l.joinToString(" ") { it.text },
                        x = l[0].l,
                        y = l[0].t,
                        matchedTarget = matchedLineMap[l]
                    )
                }

                gate.visible(found.keys)
                if (found.isEmpty()) continue

                if (BLOCKED_APPS.containsMatchIn(app) || SENSITIVE_TEXT.containsMatchIn(norm(result.text))) {
                    Live.log("Từ chối: phát hiện ứng dụng/nội dung nhạy cảm ($app)")
                    continue
                }

                for ((target, hits) in found) {
                    val h = pick(hits)
                    if (h == null) {
                        Live.log("Từ chối '$target': nhiều vị trí có điểm giống nhau")
                        continue
                    }
                    if (!gate.allow(target, SystemClock.elapsedRealtime())) continue

                    delay(c.delay)
                    val fresh = grab()
                    val moved = fresh != null &&
                        sig(fresh, h.l, h.t, h.r, h.b, 4) != sig(bmp, h.l, h.t, h.r, h.b, 4)
                    fresh?.recycle()

                    val how = if (moved || svc.pkg != app) {
                        null
                    } else {
                        svc.click(h.centerX, h.centerY)
                    }
                    val pct = (h.score * 100).toInt()
                    val status = if (how != null) "Đã nhấn ($how)" else "Từ chối (màn hình đổi)"
                    Live.log("$status '$target' $pct% @ (${h.centerX}, ${h.centerY})")

                    previousHash = 0
                    if (how != null) {
                        gate.record(target, SystemClock.elapsedRealtime())
                        if (c.pauseAfter) {
                            Live.log("Tạm dừng sau khi nhấn '$target'")
                            stopSelf()
                            return
                        }
                    }
                    break
                }
            } finally {
                bmp.recycle()
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        ClickService.instance?.hideStop()
        runCatching { display?.release() }
        runCatching { reader?.close() }
        runCatching { projection?.stop() }
        runCatching { ocr.close() }
        Live.running.value = false
        super.onDestroy()
    }
}
