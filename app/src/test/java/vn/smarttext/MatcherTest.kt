package vn.smarttext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.Normalizer

class MatcherTest {

    private fun line(s: String, y: Int = 0, conf: Float = 1f) =
        s.split(" ").mapIndexed { i, w -> Word(w, i * 100, y, i * 100 + 90, y + 40, conf) }

    @Test
    fun exactMatchHandlesCaseAndSpaces() {
        assertEquals(1, find(listOf(line("ĐĂNG  NHẬP")), "Đăng nhập", Mode.EXACT, 0.85).size)
        assertTrue(find(listOf(line("Đăng nhập ngay")), "Đăng nhập", Mode.EXACT, 0.85).isEmpty())
    }

    @Test
    fun punctuationInsensitiveMatch() {
        assertEquals(
            1,
            find(listOf(line("Xác nhận!")), "Xác nhận", Mode.EXACT, 0.85, ignorePunct = true).size
        )
        assertTrue(
            find(listOf(line("Xác nhận!")), "Xác nhận", Mode.EXACT, 0.85, ignorePunct = false).isEmpty()
        )
    }

    @Test
    fun unicodeNfdNormalizationAndVietnameseDiacritics() {
        val nfdTarget = Normalizer.normalize("Tiếp tục học tập", Normalizer.Form.NFD)
        val nfcLine = listOf(line(Normalizer.normalize("TIẾP TỤC HỌC TẬP", Normalizer.Form.NFC)))
        assertEquals(1, find(nfcLine, nfdTarget, Mode.EXACT, 0.85, ignoreCase = true).size)

        // Ensure Vietnamese diacritics remain distinct (do not fold "có" into "co").
        assertTrue(find(listOf(line("co")), "có", Mode.EXACT, 0.90).isEmpty())
    }

    @Test
    fun caseSensitiveModeEnforced() {
        assertTrue(find(listOf(line("TIẾP TỤC")), "Tiếp tục", Mode.EXACT, 0.85, ignoreCase = false).isEmpty())
        assertEquals(1, find(listOf(line("Tiếp tục")), "Tiếp tục", Mode.EXACT, 0.85, ignoreCase = false).size)
    }

    @Test
    fun partialContainsMatchReturnsTightBoundingBox() {
        val hit = pick(find(listOf(line("Đăng nhập ngay")), "Đăng nhập", Mode.CONTAINS, 0.85))
        assertNotNull(hit)
        assertEquals(0, hit!!.l)
        assertEquals(190, hit.r)
    }

    @Test
    fun containsMatchesPunctuatedAndMergedOcrElements() {
        val l = listOf(
            Word("A.", 10, 200, 50, 240, 0.95f),
            Word("Đáp", 60, 200, 140, 240, 0.95f),
            Word("án,", 150, 200, 220, 240, 0.95f),
            Word("nhanh", 230, 200, 320, 240, 0.95f)
        )
        val hit = pick(find(listOf(l), "Đáp án", Mode.CONTAINS, 0.85, ignorePunct = true))
        assertNotNull(hit)
        assertEquals(60, hit!!.l)
        assertEquals(220, hit.r)
    }

    @Test
    fun fuzzyMatchHandlesMinorOcrError() {
        val hits = find(listOf(line("Tiep tuc")), "Tiep tue", Mode.FUZZY, 0.80)
        assertEquals(1, hits.size)
    }

    @Test
    fun fuzzyMatchFindsTargetWindowInsideLongSentence() {
        // 1 edit ("Tiếp tụe" vs "Tiếp tục" -> similarity = 7/8 = 0.875 >= 0.80)
        val hits = find(
            lines = listOf(line("Chọn câu trả lời đúng: Tiếp tụe ngay bên dưới")),
            target = "Tiếp tục",
            mode = Mode.FUZZY,
            threshold = 0.80
        )
        assertEquals(1, hits.size)
        // Must highlight the tight matching window, not the entire 9-word sentence.
        assertEquals(2, hits[0].words.size)
        assertEquals("Tiếp", hits[0].words[0].text)
        assertEquals("tụe", hits[0].words[1].text)

        // 2 edits ("Tiếp tue" vs "Tiếp tục" -> similarity = 6/8 = 0.75)
        assertTrue(
            find(
                lines = listOf(line("Chọn câu trả lời đúng: Tiếp tue ngay bên dưới")),
                target = "Tiếp tục",
                mode = Mode.FUZZY,
                threshold = 0.80
            ).isEmpty()
        )
        assertEquals(
            1,
            find(
                lines = listOf(line("Chọn câu trả lời đúng: Tiếp tue ngay bên dưới")),
                target = "Tiếp tục",
                mode = Mode.FUZZY,
                threshold = 0.75
            ).size
        )
    }

    @Test
    fun fuzzyMatchRejectsUnrelatedSentence() {
        val hits = find(
            lines = listOf(line("Thời tiết hôm nay rất đẹp và nắng ấm")),
            target = "Xác nhận",
            mode = Mode.FUZZY,
            threshold = 0.80
        )
        assertTrue(hits.isEmpty())
    }

    @Test
    fun fuzzyPrioritizesExactMatchOverApproximate() {
        val hits = find(
            lines = listOf(line("Tiep tue", y = 0), line("Tiep tuc", y = 200)),
            target = "Tiep tuc",
            mode = Mode.FUZZY,
            threshold = 0.80
        )
        val chosen = pick(hits)
        assertNotNull(chosen)
        assertEquals(200, chosen!!.t)
        assertEquals(Mode.EXACT, chosen.matchKind)
    }

    @Test
    fun rejectsAmbiguousTie() {
        val hits = find(listOf(line("Xác nhận"), line("Xác nhận", y = 500)), "Xác nhận", Mode.EXACT, 0.85)
        assertNull(pick(hits))
    }

    @Test
    fun allowsDisablingAmbiguousRejection() {
        val hits = find(listOf(line("Xác nhận"), line("Xác nhận", y = 500)), "Xác nhận", Mode.EXACT, 0.85)
        assertNotNull(pick(hits, rejectAmbiguous = false))
    }

    @Test
    fun overlappingDuplicateHitsDoNotTriggerFalseAmbiguity() {
        val words = line("Xác nhận")
        val h1 = Hit(1.0, words, Mode.EXACT)
        val h2 = Hit(0.99, words, Mode.CONTAINS)
        assertNotNull(pick(listOf(h1, h2), rejectAmbiguous = true))
    }

    @Test
    fun shortTextMultipleChoiceSupport() {
        assertEquals(1, find(listOf(line("A")), "A", Mode.EXACT, 0.85, minTargetLength = 1).size)
        assertTrue(find(listOf(line("A")), "A", Mode.EXACT, 0.85, minTargetLength = 2).isEmpty())
    }

    @Test
    fun allowsZeroConfidenceFromMlKitButRejectsVeryLow() {
        assertEquals(1, find(listOf(line("Tiếp tục", conf = 0f)), "Tiếp tục", Mode.EXACT, 0.85).size)
        assertTrue(find(listOf(line("Tiếp tục", conf = 0.2f)), "Tiếp tục", Mode.EXACT, 0.85).isEmpty())
    }

    @Test
    fun evaluateTargetsRejectsTwoEqualPriorityTargets() {
        val cache = TargetCache()
        val compiled = cache.get(listOf(Target("Hà Nội"), Target("Đà Nẵng")), ignoreCase = true, ignorePunct = false)
        val cfg = Config(mode = Mode.EXACT, rejectAmbiguous = true)
        val gate = Gate(max = 5, cooldown = 300, preventRepeat = true)
        val lines = listOf(line("Hà Nội", y = 100), line("Đà Nẵng", y = 300))

        val outcome = evaluateTargets(lines, compiled, cfg, gate, nowMs = 1000L)
        assertNull(outcome.selectedHit)
        assertTrue(outcome.ambiguousTargets.isNotEmpty())
    }

    @Test
    fun evaluateTargetsSkipsHeldTargetAndSelectsNext() {
        val cache = TargetCache()
        val compiled = cache.get(listOf(Target("Hà Nội"), Target("Đà Nẵng")), ignoreCase = true, ignorePunct = false)
        val cfg = Config(mode = Mode.EXACT, rejectAmbiguous = true)
        val gate = Gate(max = 5, cooldown = 300, preventRepeat = true)
        gate.record("Hà Nội", 0L)
        val lines = listOf(line("Hà Nội", y = 100), line("Đà Nẵng", y = 300))

        val outcome = evaluateTargets(lines, compiled, cfg, gate, nowMs = 1000L)
        assertNotNull(outcome.selectedHit)
        assertEquals("Đà Nẵng", outcome.selectedTarget?.target?.text)
    }

    @Test
    fun duplicatesAndScreenTransition() {
        val g = Gate(max = 5, cooldown = 1000, preventRepeat = true)
        g.record("a", 0)
        g.visible(setOf("a"))
        assertFalse(g.allow("a", 2000))
        g.visible(emptySet())
        assertTrue(g.allow("a", 2000))
    }

    @Test
    fun maxClickLimitAndCooldown() {
        val g = Gate(max = 2, cooldown = 1000, preventRepeat = false)
        assertTrue(g.allow("ok", 0))
        g.record("ok", 0)
        assertFalse(g.allow("ok", 500))
        assertTrue(g.allow("ok", 1000))
        g.record("ok", 1000)
        assertFalse(g.allow("ok", 5000))
    }

    @Test
    fun independentPerTargetCooldownAndLiveLimitUpdates() {
        val g = Gate(max = 1, cooldown = 5000, preventRepeat = false)
        g.record("A", 0L)
        // Clicking "A" must NOT block "B".
        assertTrue(g.allow("B", 100L))
        // Per-target cooldown override shorter than global cooldown.
        assertFalse(g.allow("A", 100L, targetCooldownMs = 200L, targetMaxClicks = 2))
        assertTrue(g.allow("A", 250L, targetCooldownMs = 200L, targetMaxClicks = 2))
        // Live update increases max clicks and drops cooldown without wiping count("A").
        g.updateLimits(max = 3, cooldown = 100L, preventRepeat = false)
        assertTrue(g.allow("A", 150L))
        assertEquals(1, g.clickCount("A"))
    }

    @Test
    fun unresolvedInFlightClickBlocksConcurrentClick() {
        val g = Gate(max = 5, cooldown = 0, preventRepeat = false)
        assertTrue(g.tryBeginClick("A", 0L))
        assertFalse(g.allow("B", 10L))
        assertFalse(g.tryBeginClick("B", 10L))
        g.endClick("A", succeeded = true, now = 50L)
        assertTrue(g.allow("B", 60L))
    }
}
