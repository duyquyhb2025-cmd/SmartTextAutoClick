package vn.smarttext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PipelineComponentsTest {

    @Test
    fun coordinateMapperMapsFullCroppedAndScaledRects() {
        // Portrait 1080x2400 with bottom-half region [0.1..0.9, 0.5..0.9], scaled to 0.5x OCR bitmap
        val region = ScanRegion("r1", "Bottom", left = 0.1f, top = 0.5f, right = 0.9f, bottom = 0.9f)
        val crop = CoordinateMapper.computeCropRect(region, 1080, 2400)
        assertEquals(108, crop.left)
        assertEquals(1200, crop.top)
        assertEquals(972, crop.right)
        assertEquals(2160, crop.bottom)

        val (ocrW, ocrH) = CoordinateMapper.computeScaledSize(crop.width, crop.height, 0.5f)
        assertEquals(432, ocrW)
        assertEquals(480, ocrH)

        val mapper = CoordinateMapper(1080, 2400, crop, ocrW, ocrH)
        val mapped = mapper.toScreenRect(100, 100, 200, 150)
        assertEquals(308, mapped.left)
        assertEquals(1400, mapped.top)
        assertEquals(508, mapped.right)
        assertEquals(1500, mapped.bottom)
        assertTrue(mapper.isValidScreenRect(mapped))
    }

    @Test
    fun coordinateMapperHandlesLandscapeOrientationAndClamping() {
        val region = ScanRegion("land", "Half", left = 0.5f, top = 0.0f, right = 1.0f, bottom = 1.0f)
        val crop = CoordinateMapper.computeCropRect(region, 2400, 1080)
        val mapper = CoordinateMapper(2400, 1080, crop, crop.width, crop.height)

        val mapped = mapper.toScreenRect(-50, -10, 1500, 1200)
        assertEquals(1150, mapped.left)
        assertEquals(0, mapped.top)
        assertEquals(2400, mapped.right)
        assertEquals(1080, mapped.bottom)
        assertTrue(mapper.isValidScreenRect(mapped))
        assertFalse(mapper.isValidScreenRect(PixelRect(10, 10, 10, 50)))
    }

    @Test
    fun profilerComputesExactMinAvgMaxTotalAndSlowestStage() {
        var fakeClock = 0L
        val profiler = PipelineProfiler(clockNanos = { fakeClock })

        profiler.recordStage(PipelineStage.OCR, 40_000_000L) // 40ms
        profiler.recordStage(PipelineStage.OCR, 80_000_000L) // 80ms
        profiler.recordStage(PipelineStage.OCR, 60_000_000L) // 60ms
        profiler.recordStage(PipelineStage.MATCH, 2_000_000L) // 2ms
        profiler.recordStage(PipelineStage.CLICK, 12_000_000L) // 12ms
        profiler.recordSuccessfulClick()
        profiler.recordRejectedMatch()
        profiler.recordFrameReceived()
        profiler.recordFrameProcessed()
        profiler.recordFrameSkippedUnchanged()
        profiler.recordFrameDroppedStale(2)

        val snap = profiler.snapshot()
        assertEquals(60.0, snap.ocr.lastMs, 0.01)
        assertEquals(60.0, snap.ocr.avgMs, 0.01)
        assertEquals(40.0, snap.ocr.minMs, 0.01)
        assertEquals(80.0, snap.ocr.maxMs, 0.01)
        assertEquals(180.0, snap.ocr.totalMs, 0.01)
        assertEquals(PipelineStage.OCR, snap.slowestStage)
        assertEquals(1L, snap.successfulClicks)
        assertEquals(1L, snap.rejectedMatches)
        assertEquals(2L, snap.framesDroppedStale)

        fakeClock = 5_000_000L
        profiler.recordSince(PipelineStage.VALIDATE, 1_000_000L)
        assertEquals(4.0, profiler.snapshot().validate.lastMs, 0.01)
    }

    @Test
    fun configStoreLiveUpdatesAndPresets() {
        val initial = Config()
        assertEquals(200L, initial.interval)
        assertEquals(0L, initial.delay)
        assertEquals(300L, initial.cooldown)

        val ultra = ScanPreset.ULTRA_FAST.applyTo(initial)
        ConfigStore.update(ultra)
        assertEquals(ScanPreset.ULTRA_FAST, ConfigStore.current.preset)
        assertEquals(80L, ConfigStore.current.interval)
        assertEquals(0L, ConfigStore.current.delay)
        assertTrue(ConfigStore.current.adaptiveScanning)
        assertTrue(ConfigStore.current.fastOcrScale < 1.0f)

        val v1 = ConfigStore.version.value
        val k1 = ConfigStore.current.scanSignatureKey()
        ConfigStore.update(ConfigStore.current.copy(targets = listOf(Target("Đáp án A"))))
        assertTrue(ConfigStore.version.value > v1)
        assertNotEquals(k1, ConfigStore.current.scanSignatureKey())

        // Reset back to balanced defaults for cleanliness
        ConfigStore.update(Config())
    }

    @Test
    fun benchmarkLegacyStyleVsOptimizedMatcher() {
        // Synthetic multiple-choice screen: 12 lines with Vietnamese text.
        val lines = List(12) { idx ->
            val txt = when (idx) {
                7 -> "Câu trả lời đúng là Tiếp tục học tập"
                else -> "Lựa chọn số $idx với nội dung trắc nghiệm mẫu $idx"
            }
            txt.split(" ").mapIndexed { wi, w ->
                Word(w, wi * 90, idx * 120, wi * 90 + 80, idx * 120 + 40, 0.96f)
            }
        }
        val targets = listOf(Target("Tiếp tục học tập"), Target("Xác nhận đáp án"), Target("Bỏ qua câu hỏi"))
        val iterations = 500

        // Baseline: recompile regexes & re-normalize target every call with naive per-row IntArray edit distance.
        fun legacyNorm(s: String): String {
            var x = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFC).lowercase()
            x = x.replace(Regex("\\p{P}"), " ")
            return x.replace(Regex("[\\s\\u00A0]+"), " ").trim()
        }
        fun legacySim(a: String, b: String): Double {
            if (a == b) return 1.0
            if (a.isEmpty() || b.isEmpty()) return 0.0
            var prev = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                val cur = IntArray(b.length + 1)
                cur[0] = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
                }
                prev = cur
            }
            return 1.0 - prev[b.length].toDouble() / maxOf(a.length, b.length, 1)
        }

        // Warmup
        val cache = TargetCache()
        val cfg = Config(mode = Mode.FUZZY, threshold = 0.80f, ignorePunct = true)
        val gate = Gate(5, 300, true)
        repeat(50) {
            val compiled = cache.get(targets, cfg.ignoreCase, cfg.ignorePunct)
            evaluateTargets(lines, compiled, cfg, gate, 1000L)
            targets.forEach { t ->
                val nt = legacyNorm(t.text)
                lines.forEach { l -> legacySim(legacyNorm(l.joinToString(" ") { it.text }), nt) }
            }
        }

        val t0 = System.nanoTime()
        var legacyOps = 0
        repeat(iterations) {
            targets.forEach { t ->
                val nt = legacyNorm(t.text)
                lines.forEach { l ->
                    if (legacySim(legacyNorm(l.joinToString(" ") { it.text }), nt) >= 0.80) legacyOps++
                }
            }
        }
        val legacyMs = (System.nanoTime() - t0) / 1_000_000.0

        val exactCfg = Config(mode = Mode.EXACT, threshold = 0.85f, ignorePunct = true)
        val tExact = System.nanoTime()
        var exactCalls = 0
        repeat(iterations) {
            val compiled = cache.get(targets, exactCfg.ignoreCase, exactCfg.ignorePunct)
            evaluateTargets(lines, compiled, exactCfg, gate, 1000L)
            exactCalls++
        }
        val optExactMs = (System.nanoTime() - tExact) / 1_000_000.0

        val containsCfg = Config(mode = Mode.CONTAINS, threshold = 0.85f, ignorePunct = true)
        val tContains = System.nanoTime()
        var containsHits = 0
        repeat(iterations) {
            val compiled = cache.get(targets, containsCfg.ignoreCase, containsCfg.ignorePunct)
            if (evaluateTargets(lines, compiled, containsCfg, gate, 1000L).selectedHit != null) containsHits++
        }
        val optContainsMs = (System.nanoTime() - tContains) / 1_000_000.0

        val t1 = System.nanoTime()
        var optMatches = 0
        repeat(iterations) {
            val compiled = cache.get(targets, cfg.ignoreCase, cfg.ignorePunct)
            val outcome = evaluateTargets(lines, compiled, cfg, gate, 1000L)
            if (outcome.selectedHit != null) optMatches++
        }
        val optFuzzyMs = (System.nanoTime() - t1) / 1_000_000.0

        println(
            "BENCHMARK (500 iters, 12 lines x 3 targets): " +
                "legacy_wholeline=${"%.2f".format(legacyMs)}ms (hits=$legacyOps) | " +
                "opt_exact=${"%.2f".format(optExactMs)}ms (runs=$exactCalls) | " +
                "opt_contains=${"%.2f".format(optContainsMs)}ms (hits=$containsHits) | " +
                "opt_fuzzy_windowed=${"%.2f".format(optFuzzyMs)}ms (hits=$optMatches)"
        )
        // Optimized windowed matcher finds the embedded target whereas legacy whole-line fuzzy missed it!
        assertEquals(iterations, containsHits)
        assertEquals(iterations, optMatches)
        assertEquals(0, legacyOps)
    }
}
