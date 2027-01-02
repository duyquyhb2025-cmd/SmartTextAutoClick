package vn.smarttext

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private val BLOCKED_APPS = Regex(
    "permissioncontroller|packageinstaller|systemui|com\\.android\\.settings|com\\.android\\.vending|bank|momo|zalopay|vnpay|vietcombank|techcombank|mb\\.bank|bidv|agribank",
    RegexOption.IGNORE_CASE
)

private val SENSITIVE_TEXT = Regex(
    "thanh toán|chuyển tiền|mua ngay|đặt hàng|otp|checkout|payment|pay now|purchase|buy now|xóa tài khoản|delete account",
    RegexOption.IGNORE_CASE
)

class CaptureService : Service() {

    private val pipelineExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SmartTextPipeline").apply {
            priority = Thread.NORM_PRIORITY + 1
        }
    }
    private val pipelineDispatcher = pipelineExecutor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + pipelineDispatcher)

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null

    private val ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val frameBuffer = FrameBuffer()
    private val targetCache = TargetCache()
    private val profiler = PipelineProfiler(clockNanos = SystemClock::elapsedRealtimeNanos)

    // Single-flight OCR guard + latest-frame wake-up signaling (no queue accumulation).
    private val ocrInFlight = AtomicBoolean(false)
    private val pendingFramesWhileBusy = AtomicInteger(0)
    private val frameEpoch = AtomicLong(0L)
    private val needsResize = AtomicBoolean(true)
    private val stopping = AtomicBoolean(false)
    private val wakeup = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var screenWidth = 0

    @Volatile
    private var screenHeight = 0

    @Volatile
    private var lastScannedSig: Int? = null

    @Volatile
    private var lastScannedConfigKey: Int = 0

    @Volatile
    private var lastScannedPkg: String? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        val data: Intent? = i?.let { IntentCompat.getParcelableExtra(it, "data", Intent::class.java) }
        if (i?.action == "STOP" || (data == null && projection == null)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null || data == null) return START_NOT_STICKY

        startForegroundNotification()

        val mpMgr = getSystemService(MediaProjectionManager::class.java)
        val proj = mpMgr.getMediaProjection(i.getIntExtra("code", 0), data)
        if (proj == null) {
            Live.log("Không thể khởi tạo MediaProjection")
            stopSelf()
            return START_NOT_STICKY
        }
        projection = proj

        val ht = HandlerThread("SmartTextCapture").apply { start() }
        captureThread = ht
        val handler = Handler(ht.looper)
        captureHandler = handler

        // Android 14+ requires registering a callback before createVirtualDisplay.
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                Live.log("Phiên chụp màn hình đã dừng")
                stopSelf()
            }
        }
        projectionCallback = callback
        proj.registerCallback(callback, handler)

        val dm = getSystemService(DisplayManager::class.java)
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) {
                    needsResize.set(true)
                    invalidateFrameCache()
                    wakeup.trySend(Unit)
                }
            }
        }
        displayListener = listener
        dm.registerDisplayListener(listener, handler)

        // Hook accessibility window transitions to wake adaptive scanning immediately.
        ClickService.instance?.onScreenChanged = {
            if (!stopping.get()) {
                wakeup.trySend(Unit)
            }
        }

        // Observe live configuration updates without restarting the service.
        scope.launch {
            ConfigStore.ensureLoaded(applicationContext)
            ConfigStore.version.collectLatest {
                val cfg = ConfigStore.current
                val sigKey = cfg.scanSignatureKey()
                if (sigKey != lastScannedConfigKey) {
                    invalidateFrameCache()
                    wakeup.trySend(Unit)
                }
            }
        }

        profiler.reset()
        Live.metrics.value = profiler.snapshot()
        Live.running.value = true
        Live.statusText.value = "Đang khởi động..."
        Live.log("Bắt đầu quét màn hình (${ConfigStore.current.preset.label})")

        scope.launch {
            try {
                runPipelineLoop()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Live.log("Lỗi pipeline: ${e.message ?: e.javaClass.simpleName}")
                stopSelf()
            } finally {
                // Close ML Kit client safely on the same single-thread dispatcher after any OCR finishes.
                runCatching { ocr.close() }
                frameBuffer.release()
                targetCache.clear()
            }
        }

        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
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
    }

    private fun invalidateFrameCache() {
        lastScannedSig = null
        frameEpoch.incrementAndGet()
    }

    private fun ensureDisplayAndReader(): Boolean {
        if (!needsResize.get() && reader != null && screenWidth > 0 && screenHeight > 0) {
            return true
        }
        val disp = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?: return false
        @Suppress("DEPRECATION")
        val m = DisplayMetrics().also { disp.getRealMetrics(it) }
        if (m.widthPixels <= 0 || m.heightPixels <= 0) return false

        screenWidth = m.widthPixels
        screenHeight = m.heightPixels

        val currentReader = reader
        if (currentReader != null && currentReader.width == m.widthPixels && currentReader.height == m.heightPixels) {
            needsResize.set(false)
            return true
        }

        val handler = captureHandler ?: return false
        val newReader = ImageReader.newInstance(m.widthPixels, m.heightPixels, PixelFormat.RGBA_8888, 3)
        newReader.setOnImageAvailableListener({
            if (stopping.get()) return@setOnImageAvailableListener
            profiler.recordFrameReceived()
            if (ocrInFlight.get()) {
                pendingFramesWhileBusy.incrementAndGet()
            }
            wakeup.trySend(Unit)
        }, handler)

        val proj = projection ?: run {
            newReader.close()
            return false
        }

        val existingDisplay = display
        if (existingDisplay != null) {
            existingDisplay.resize(newReader.width, newReader.height, m.densityDpi)
            existingDisplay.setSurface(newReader.surface)
        } else {
            display = proj.createVirtualDisplay(
                "scan",
                newReader.width,
                newReader.height,
                m.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newReader.surface,
                null,
                handler
            )
        }

        currentReader?.setOnImageAvailableListener(null, null)
        currentReader?.close()
        reader = newReader
        needsResize.set(false)
        invalidateFrameCache()
        return true
    }

    private fun resolveActiveRegions(cfg: Config, w: Int, h: Int): List<Pair<String?, PixelRect>> {
        if (!cfg.useRegions) return listOf(null to PixelRect(0, 0, w, h))
        val enabled = cfg.scanRegions.filter { it.enabled }
        if (enabled.isEmpty()) return listOf(null to PixelRect(0, 0, w, h))
        return enabled.map { reg ->
            val rect = CoordinateMapper.computeCropRect(reg, w, h)
            reg.name to rect
        }.filter { it.second.isValid }
            .ifEmpty { listOf(null to PixelRect(0, 0, w, h)) }
    }

    private suspend fun runPipelineLoop() {
        val initialCfg = ConfigStore.ensureLoaded(applicationContext)
        val gate = Gate(initialCfg.max, initialCfg.cooldown, initialCfg.preventRepeat)

        var lastMetricsPushMs = 0L
        var lastCycleStartMs = 0L

        while (!stopping.get()) {
            val svc = ClickService.instance ?: run {
                Live.log("Trợ năng đã tắt — dừng quét")
                Live.statusText.value = "Trợ năng đã tắt"
                stopSelf()
                return
            }
            svc.showStop()

            // Atomic snapshot of live config for this entire scan-to-click cycle.
            val cfg = ConfigStore.current
            gate.updateLimits(cfg.max, cfg.cooldown, cfg.preventRepeat)

            if (!ensureDisplayAndReader()) {
                delay(50)
                continue
            }

            // Adaptive vs fixed-interval scheduling.
            val nowMs = SystemClock.elapsedRealtime()
            val minSpacingMs = when {
                !cfg.adaptiveScanning -> cfg.interval
                cfg.preset == ScanPreset.ULTRA_FAST -> 0L
                else -> (cfg.interval / 4L).coerceIn(16L, 100L)
            }
            val elapsedSinceLast = nowMs - lastCycleStartMs
            if (lastCycleStartMs > 0L && elapsedSinceLast < minSpacingMs) {
                delay(minSpacingMs - elapsedSinceLast)
            }
            lastCycleStartMs = SystemClock.elapsedRealtime()

            // Ensure single-flight OCR and account for frames discarded while busy.
            val dropped = pendingFramesWhileBusy.getAndSet(0)
            if (dropped > 1) {
                profiler.recordFrameDroppedStale((dropped - 1).toLong())
            }

            val captureStartNs = profiler.nowNanos()
            val image = reader?.acquireLatestImage()
            if (image == null) {
                // Wait for next frame notification, window event, config change, or poll timeout.
                val waitMs = if (cfg.adaptiveScanning) cfg.interval.coerceIn(50L, 1000L) else cfg.interval
                Live.statusText.value = "Chờ khung hình mới (${cfg.preset.label})"
                withTimeoutOrNull(waitMs) { wakeup.receive() }
                continue
            }
            profiler.recordSince(PipelineStage.CAPTURE, captureStartNs)

            val app = svc.pkg
            if (app == null || app == packageName) {
                image.close()
                Live.statusText.value = if (app == packageName) "Tạm dừng (trong SmartText)" else "Đang chờ ứng dụng mục tiêu"
                withTimeoutOrNull(cfg.interval.coerceIn(80L, 600L)) { wakeup.receive() }
                continue
            }

            val imgW = image.width
            val imgH = image.height
            if (imgW != screenWidth || imgH != screenHeight) {
                image.close()
                needsResize.set(true)
                continue
            }

            val cycleEpoch = frameEpoch.get()
            val configSigKey = cfg.scanSignatureKey()
            val regions = resolveActiveRegions(cfg, imgW, imgH)
            val hashRegions = if (cfg.useRegions && cfg.scanRegions.any { it.enabled }) {
                regions.map { it.second }
            } else {
                emptyList()
            }

            val prepStartNs = profiler.nowNanos()
            val frameSig = frameBuffer.computeSignature(image, hashRegions)
            val unchanged = frameSig == lastScannedSig &&
                configSigKey == lastScannedConfigKey &&
                app == lastScannedPkg

            if (unchanged) {
                image.close()
                profiler.recordFrameSkippedUnchanged()
                val waitMs = if (cfg.adaptiveScanning) cfg.interval.coerceIn(50L, 800L) else cfg.interval
                Live.statusText.value = "Màn hình không đổi"
                maybePublishMetrics(lastMetricsPushMs, force = false)?.let { lastMetricsPushMs = it }
                withTimeoutOrNull(waitMs) { wakeup.receive() }
                continue
            }

            // Copy Image into reusable backing Bitmap, then immediately close Image so ImageReader never stalls.
            val backingBmp = try {
                frameBuffer.copyImageToBacking(image)
            } finally {
                image.close()
            }

            val detectionStartNs = profiler.nowNanos()
            val compiledTargets = targetCache.get(cfg.targets, cfg.ignoreCase, cfg.ignorePunct)
            if (compiledTargets.isEmpty()) {
                lastScannedSig = frameSig
                lastScannedConfigKey = configSigKey
                lastScannedPkg = app
                Live.statusText.value = "Chưa có từ khóa đang bật"
                Live.currentTarget.value = null
                withTimeoutOrNull(cfg.interval.coerceIn(100L, 1000L)) { wakeup.receive() }
                continue
            }

            val allLines = mutableListOf<List<Word>>()
            val lineRegionMap = HashMap<List<Word>, String?>()
            val fullTextBuilder = StringBuilder()

            var prepAccumNs = profiler.nowNanos() - prepStartNs
            var ocrAccumNs = 0L
            var abortedStale = false

            if (!ocrInFlight.compareAndSet(false, true)) {
                continue
            }

            try {
                Live.statusText.value = "Đang quét OCR (${regions.size} vùng)"
                for ((regionName, cropRect) in regions) {
                    if (stopping.get() || frameEpoch.get() != cycleEpoch || svc.pkg != app) {
                        abortedStale = true
                        break
                    }

                    val rPrepStart = profiler.nowNanos()
                    val (ocrW, ocrH) = CoordinateMapper.computeScaledSize(
                        srcWidth = cropRect.width,
                        srcHeight = cropRect.height,
                        scale = cfg.fastOcrScale
                    )
                    val ocrBmp = frameBuffer.prepareOcrBitmap(
                        backing = backingBmp,
                        imgWidth = imgW,
                        imgHeight = imgH,
                        cropRect = cropRect,
                        outWidth = ocrW,
                        outHeight = ocrH
                    )
                    val mapper = CoordinateMapper(
                        screenWidth = imgW,
                        screenHeight = imgH,
                        cropRect = cropRect,
                        ocrWidth = ocrBmp.width,
                        ocrHeight = ocrBmp.height
                    )
                    prepAccumNs += profiler.nowNanos() - rPrepStart

                    val rOcrStart = profiler.nowNanos()
                    val result = ocr.process(InputImage.fromBitmap(ocrBmp, 0)).await()
                    ocrAccumNs += profiler.nowNanos() - rOcrStart

                    if (stopping.get() || frameEpoch.get() != cycleEpoch || svc.pkg != app) {
                        abortedStale = true
                        break
                    }

                    if (result.text.isNotEmpty()) {
                        if (fullTextBuilder.isNotEmpty()) fullTextBuilder.append('\n')
                        fullTextBuilder.append(result.text)
                    }

                    for (block in result.textBlocks) {
                        for (line in block.lines) {
                            val words = ArrayList<Word>(line.elements.size)
                            for (e in line.elements) {
                                val box = e.boundingBox ?: continue
                                val mapped = mapper.mapWord(
                                    Word(e.text, box.left, box.top, box.right, box.bottom, e.confidence)
                                )
                                words.add(mapped)
                            }
                            if (words.isNotEmpty()) {
                                allLines.add(words)
                                lineRegionMap[words] = regionName
                            }
                        }
                    }
                }
            } finally {
                ocrInFlight.set(false)
            }

            if (abortedStale) {
                profiler.recordFrameDroppedStale()
                Live.statusText.value = "Bỏ qua khung hình cũ"
                continue
            }

            profiler.recordStage(PipelineStage.PREP, prepAccumNs)
            profiler.recordStage(PipelineStage.OCR, ocrAccumNs)
            profiler.recordFrameProcessed()

            lastScannedSig = frameSig
            lastScannedConfigKey = configSigKey
            lastScannedPkg = app

            // Matching stage (completely off the main thread).
            val matchStartNs = profiler.nowNanos()
            val outcome = evaluateTargets(
                lines = allLines,
                compiledTargets = compiledTargets,
                cfg = cfg,
                gate = gate,
                nowMs = SystemClock.elapsedRealtime()
            )
            profiler.recordSince(PipelineStage.MATCH, matchStartNs)

            gate.visible(outcome.visibleTargetTexts)

            // Publish OCR preview without blocking clicking!
            val ocrPreview = allLines.map { line ->
                val avgConf = line.filter { it.conf > 0f }
                    .takeIf { it.isNotEmpty() }
                    ?.map { it.conf }
                    ?.average()
                    ?.toFloat() ?: 0f
                OcrLineItem(
                    text = line.joinToString(" ") { it.text },
                    x = line[0].l,
                    y = line[0].t,
                    matchedTarget = outcome.matchedByLine[line],
                    regionName = lineRegionMap[line],
                    confidence = avgConf
                )
            }
            Live.ocr.value = ocrPreview

            for (amb in outcome.ambiguousTargets) {
                profiler.recordRejectedMatch()
                Live.log("Từ chối '$amb': nhiều vị trí có điểm tương tự")
            }

            val selectedTarget = outcome.selectedTarget
            val selectedHit = outcome.selectedHit
            if (selectedTarget == null || selectedHit == null) {
                Live.currentTarget.value = null
                Live.statusText.value = if (outcome.visibleTargetTexts.isEmpty()) {
                    "Đang quét (${allLines.size} dòng)"
                } else {
                    "Đang chờ hết giãn cách / lọc trùng"
                }
                maybePublishMetrics(lastMetricsPushMs, force = false)?.let { lastMetricsPushMs = it }
                if (!cfg.adaptiveScanning) {
                    val elapsed = SystemClock.elapsedRealtime() - lastCycleStartMs
                    val remain = cfg.interval - elapsed
                    if (remain > 0L) delay(remain)
                }
                continue
            }

            val targetText = selectedTarget.target.text
            Live.currentTarget.value = targetText

            // Safety checks against blocked/sensitive apps and sensitive text.
            val fullTextNorm = norm(fullTextBuilder.toString(), ignoreCase = true, ignorePunct = false)
            if (BLOCKED_APPS.containsMatchIn(app) || SENSITIVE_TEXT.containsMatchIn(fullTextNorm)) {
                profiler.recordRejectedMatch()
                Live.log("Từ chối: phát hiện ứng dụng/nội dung nhạy cảm ($app)")
                Live.statusText.value = "Chặn nội dung nhạy cảm"
                maybePublishMetrics(lastMetricsPushMs, force = true)?.let { lastMetricsPushMs = it }
                continue
            }

            // Coordinate validation & freshness verification immediately before click dispatch.
            val validateStartNs = profiler.nowNanos()
            val hitRect = selectedHit.toPixelRect()
            val mapperCheck = CoordinateMapper(imgW, imgH)
            if (!mapperCheck.isValidScreenRect(hitRect)) {
                profiler.recordSince(PipelineStage.VALIDATE, validateStartNs)
                profiler.recordRejectedMatch()
                Live.log("Từ chối '$targetText': tọa độ không hợp lệ $hitRect")
                continue
            }

            if (!gate.tryBeginClick(
                    t = targetText,
                    now = SystemClock.elapsedRealtime(),
                    targetCooldownMs = selectedTarget.target.cooldownMs,
                    targetMaxClicks = selectedTarget.target.maxClicks
                )
            ) {
                profiler.recordSince(PipelineStage.VALIDATE, validateStartNs)
                continue
            }

            var clickSucceeded = false
            try {
                // Optional click delay (0 ms fast-path skips delay completely).
                if (cfg.delay > 0L) {
                    delay(cfg.delay)
                }

                // Re-check screen freshness right before clicking to prevent stale-coordinate clicks.
                val freshMoved = hasTargetRegionChanged(backingBmp, imgW, imgH, hitRect)
                val pkgChanged = svc.pkg != app
                val epochChanged = frameEpoch.get() != cycleEpoch
                profiler.recordSince(PipelineStage.VALIDATE, validateStartNs)

                if (stopping.get() || freshMoved || pkgChanged || epochChanged) {
                    profiler.recordRejectedMatch()
                    val reason = when {
                        stopping.get() -> "đã dừng"
                        pkgChanged -> "đổi ứng dụng"
                        epochChanged -> "khung hình cũ"
                        else -> "vị trí nút thay đổi"
                    }
                    Live.log("Từ chối '$targetText' ($reason) @ (${hitRect.centerX}, ${hitRect.centerY})")
                    invalidateFrameCache()
                    continue
                }

                // Immediate click dispatch (prefer node ACTION_CLICK, verified gesture fallback).
                Live.statusText.value = "Đang nhấn '$targetText'..."
                val clickResult = svc.executeClick(hitRect, app, imgW, imgH)
                profiler.recordStage(PipelineStage.CLICK, clickResult.dispatchLatencyNs)

                val pct = (selectedHit.score * 100).toInt()
                if (clickResult.succeeded) {
                    clickSucceeded = true
                    profiler.recordSuccessfulClick()
                    profiler.recordSince(PipelineStage.TOTAL, detectionStartNs)
                    val totalMs = profiler.snapshot().total.lastMs
                    Live.log(
                        "Đã nhấn (${clickResult.method}) '$targetText' $pct% " +
                            "@ (${hitRect.centerX}, ${hitRect.centerY}) • ${"%.1f".format(totalMs)}ms"
                    )
                    Live.statusText.value = "Đã nhấn '$targetText'"
                } else {
                    profiler.recordRejectedMatch()
                    Live.log(
                        "Từ chối '$targetText' (${clickResult.reason}) @ (${hitRect.centerX}, ${hitRect.centerY})"
                    )
                    Live.statusText.value = "Nhấn thất bại (${clickResult.reason})"
                }

                // Always invalidate signature after an interaction attempt so the resulting screen is scanned.
                invalidateFrameCache()
            } finally {
                gate.endClick(targetText, clickSucceeded, SystemClock.elapsedRealtime())
            }

            maybePublishMetrics(lastMetricsPushMs, force = true)?.let { lastMetricsPushMs = it }

            if (clickSucceeded && cfg.pauseAfter) {
                Live.log("Dừng sau khi nhấn '$targetText'")
                Live.statusText.value = "Đã hoàn tất & dừng"
                stopSelf()
                return
            }
        }
    }

    /**
     * Checks whether a newer frame exists in the ImageReader and whether pixels inside [rect]
     * changed compared to the scanned [referenceBacking] bitmap.
     */
    private fun hasTargetRegionChanged(
        referenceBacking: android.graphics.Bitmap,
        imgW: Int,
        imgH: Int,
        rect: PixelRect
    ): Boolean {
        val fresh = reader?.acquireLatestImage() ?: return false
        return try {
            val plane = fresh.planes[0]
            val buf = plane.buffer
            val rs = plane.rowStride
            val ps = plane.pixelStride
            if (fresh.width != imgW || fresh.height != imgH) return true

            val step = maxOf(4, minOf(rect.width, rect.height) / 10)
            var y = rect.top.coerceIn(0, imgH - 1)
            val maxY = rect.bottom.coerceIn(0, imgH)
            val minX = rect.left.coerceIn(0, imgW - 1)
            val maxX = rect.right.coerceIn(0, imgW)
            val limit = buf.limit()
            var samples = 0
            var diffs = 0

            while (y < maxY) {
                var x = minX
                val rowOff = y * rs
                while (x < maxX) {
                    val off = rowOff + x * ps
                    if (off + 3 < limit) {
                        val r = buf.get(off).toInt() and 0xFF
                        val g = buf.get(off + 1).toInt() and 0xFF
                        val b = buf.get(off + 2).toInt() and 0xFF
                        val refPx = referenceBacking.getPixel(x, y)
                        val rr = (refPx shr 16) and 0xFF
                        val rg = (refPx shr 8) and 0xFF
                        val rb = refPx and 0xFF
                        samples++
                        if (kotlin.math.abs(r - rr) + kotlin.math.abs(g - rg) + kotlin.math.abs(b - rb) > 36) {
                            diffs++
                        }
                    }
                    x += step
                }
                y += step
            }
            samples > 0 && diffs.toDouble() / samples.toDouble() > 0.25
        } catch (_: Exception) {
            false
        } finally {
            fresh.close()
        }
    }

    private fun maybePublishMetrics(lastPushMs: Long, force: Boolean): Long? {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastPushMs < 180L) return null
        Live.metrics.value = profiler.snapshot()
        return now
    }

    override fun onDestroy() {
        stopping.set(true)
        wakeup.trySend(Unit)
        ClickService.instance?.let { svc ->
            svc.onScreenChanged = null
            svc.hideStop()
        }
        displayListener?.let { listener ->
            runCatching { getSystemService(DisplayManager::class.java).unregisterDisplayListener(listener) }
        }
        displayListener = null
        reader?.setOnImageAvailableListener(null, null)
        projectionCallback?.let { cb ->
            runCatching { projection?.unregisterCallback(cb) }
        }
        projectionCallback = null

        scope.cancel()
        runCatching { display?.release() }
        display = null
        runCatching { reader?.close() }
        reader = null
        runCatching { projection?.stop() }
        projection = null
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        pipelineExecutor.shutdown()

        Live.running.value = false
        Live.currentTarget.value = null
        Live.statusText.value = "Đã dừng"
        Live.metrics.value = profiler.snapshot()
        super.onDestroy()
    }
}
