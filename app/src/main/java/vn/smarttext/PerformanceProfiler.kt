package vn.smarttext

import kotlin.math.max
import kotlin.math.min

enum class PipelineStage(val label: String) {
    CAPTURE("Chụp màn hình"),
    PREP("Chuẩn bị ảnh"),
    OCR("Nhận diện OCR"),
    MATCH("So khớp chữ"),
    VALIDATE("Kiểm tra tọa độ"),
    CLICK("Thực thi nhấn"),
    TOTAL("Tổng nhận diện→nhấn")
}

data class StageMetrics(
    val lastMs: Double = 0.0,
    val avgMs: Double = 0.0,
    val minMs: Double = 0.0,
    val maxMs: Double = 0.0,
    val totalMs: Double = 0.0,
    val count: Long = 0L
) {
    val hasData: Boolean get() = count > 0L
}

data class PipelineMetrics(
    val capture: StageMetrics = StageMetrics(),
    val prep: StageMetrics = StageMetrics(),
    val ocr: StageMetrics = StageMetrics(),
    val match: StageMetrics = StageMetrics(),
    val validate: StageMetrics = StageMetrics(),
    val click: StageMetrics = StageMetrics(),
    val total: StageMetrics = StageMetrics(),
    val successfulClicks: Long = 0L,
    val rejectedMatches: Long = 0L,
    val framesReceived: Long = 0L,
    val framesProcessed: Long = 0L,
    val framesSkippedUnchanged: Long = 0L,
    val framesDroppedStale: Long = 0L,
    val slowestStage: PipelineStage? = null
) {
    fun stage(stage: PipelineStage): StageMetrics = when (stage) {
        PipelineStage.CAPTURE -> capture
        PipelineStage.PREP -> prep
        PipelineStage.OCR -> ocr
        PipelineStage.MATCH -> match
        PipelineStage.VALIDATE -> validate
        PipelineStage.CLICK -> click
        PipelineStage.TOTAL -> total
    }
}

/**
 * Thread-safe monotonic-clock stage statistics tracker.
 * Computes exact last, min, max, rolling average, and total processing time in milliseconds.
 */
class StageTracker {
    private var lastNs: Long = 0L
    private var minNs: Long = Long.MAX_VALUE
    private var maxNs: Long = 0L
    private var totalNs: Long = 0L
    private var count: Long = 0L

    @Synchronized
    fun recordNanos(elapsedNs: Long) {
        val safe = max(0L, elapsedNs)
        lastNs = safe
        minNs = min(minNs, safe)
        maxNs = max(maxNs, safe)
        totalNs += safe
        count += 1L
    }

    @Synchronized
    fun snapshot(): StageMetrics {
        if (count == 0L) return StageMetrics()
        val nsToMs = 1_000_000.0
        return StageMetrics(
            lastMs = lastNs / nsToMs,
            avgMs = (totalNs.toDouble() / count.toDouble()) / nsToMs,
            minMs = minNs / nsToMs,
            maxMs = maxNs / nsToMs,
            totalMs = totalNs / nsToMs,
            count = count
        )
    }

    @Synchronized
    fun reset() {
        lastNs = 0L
        minNs = Long.MAX_VALUE
        maxNs = 0L
        totalNs = 0L
        count = 0L
    }
}

/**
 * Aggregates real measured timing and counters across the entire capture-to-click pipeline.
 * Uses an injectable monotonic nanosecond clock so unit tests can verify calculations deterministically.
 */
class PipelineProfiler(
    private val clockNanos: () -> Long = System::nanoTime
) {
    private val capture = StageTracker()
    private val prep = StageTracker()
    private val ocr = StageTracker()
    private val match = StageTracker()
    private val validate = StageTracker()
    private val click = StageTracker()
    private val total = StageTracker()

    @Volatile
    private var successfulClicks = 0L

    @Volatile
    private var rejectedMatches = 0L

    @Volatile
    private var framesReceived = 0L

    @Volatile
    private var framesProcessed = 0L

    @Volatile
    private var framesSkippedUnchanged = 0L

    @Volatile
    private var framesDroppedStale = 0L

    private val counterLock = Any()

    fun nowNanos(): Long = clockNanos()

    fun recordStage(stage: PipelineStage, elapsedNanos: Long) {
        tracker(stage).recordNanos(elapsedNanos)
    }

    fun recordSince(stage: PipelineStage, startNanos: Long) {
        tracker(stage).recordNanos(clockNanos() - startNanos)
    }

    fun recordFrameReceived() = synchronized(counterLock) { framesReceived++ }
    fun recordFrameProcessed() = synchronized(counterLock) { framesProcessed++ }
    fun recordFrameSkippedUnchanged() = synchronized(counterLock) { framesSkippedUnchanged++ }
    fun recordFrameDroppedStale(count: Long = 1L) = synchronized(counterLock) { framesDroppedStale += max(1L, count) }
    fun recordSuccessfulClick() = synchronized(counterLock) { successfulClicks++ }
    fun recordRejectedMatch() = synchronized(counterLock) { rejectedMatches++ }

    fun snapshot(): PipelineMetrics {
        val c = capture.snapshot()
        val p = prep.snapshot()
        val o = ocr.snapshot()
        val m = match.snapshot()
        val v = validate.snapshot()
        val k = click.snapshot()
        val t = total.snapshot()

        val slowest = listOf(
            PipelineStage.CAPTURE to c,
            PipelineStage.PREP to p,
            PipelineStage.OCR to o,
            PipelineStage.MATCH to m,
            PipelineStage.VALIDATE to v,
            PipelineStage.CLICK to k
        ).filter { it.second.hasData }
            .maxByOrNull { it.second.avgMs }
            ?.first

        return synchronized(counterLock) {
            PipelineMetrics(
                capture = c,
                prep = p,
                ocr = o,
                match = m,
                validate = v,
                click = k,
                total = t,
                successfulClicks = successfulClicks,
                rejectedMatches = rejectedMatches,
                framesReceived = framesReceived,
                framesProcessed = framesProcessed,
                framesSkippedUnchanged = framesSkippedUnchanged,
                framesDroppedStale = framesDroppedStale,
                slowestStage = slowest
            )
        }
    }

    fun reset() {
        PipelineStage.entries.forEach { tracker(it).reset() }
        synchronized(counterLock) {
            successfulClicks = 0L
            rejectedMatches = 0L
            framesReceived = 0L
            framesProcessed = 0L
            framesSkippedUnchanged = 0L
            framesDroppedStale = 0L
        }
    }

    private fun tracker(stage: PipelineStage): StageTracker = when (stage) {
        PipelineStage.CAPTURE -> capture
        PipelineStage.PREP -> prep
        PipelineStage.OCR -> ocr
        PipelineStage.MATCH -> match
        PipelineStage.VALIDATE -> validate
        PipelineStage.CLICK -> click
        PipelineStage.TOTAL -> total
    }
}
