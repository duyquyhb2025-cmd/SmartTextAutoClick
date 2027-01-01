package vn.smarttext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
    }

    @Test
    fun partialContainsMatch() {
        val hit = pick(find(listOf(line("Đăng nhập ngay")), "Đăng nhập", Mode.CONTAINS, 0.85))
        assertEquals(190, hit!!.r)
    }

    @Test
    fun fuzzyMatchHandlesMinorOcrError() {
        val hits = find(listOf(line("Tiep tuc")), "Tiep tue", Mode.FUZZY, 0.80)
        assertEquals(1, hits.size)
    }

    @Test
    fun rejectsAmbiguousTie() {
        val hits = find(listOf(line("Xác nhận"), line("Xác nhận", y = 500)), "Xác nhận", Mode.EXACT, 0.85)
        assertNull(pick(hits))
    }

    @Test
    fun allowsZeroConfidenceFromMlKitButRejectsVeryLow() {
        assertEquals(1, find(listOf(line("Tiếp tục", conf = 0f)), "Tiếp tục", Mode.EXACT, 0.85).size)
        assertTrue(find(listOf(line("Tiếp tục", conf = 0.2f)), "Tiếp tục", Mode.EXACT, 0.85).isEmpty())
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
}
