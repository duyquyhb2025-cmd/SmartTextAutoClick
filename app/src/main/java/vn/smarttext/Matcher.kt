package vn.smarttext

import java.text.Normalizer

enum class Mode { EXACT, CONTAINS, FUZZY }

data class Target(val text: String, val on: Boolean = true)

data class Word(
    val text: String,
    val l: Int,
    val t: Int,
    val r: Int,
    val b: Int,
    val conf: Float = 1f
)

data class Hit(val score: Double, val words: List<Word>) {
    val l get() = words.minOf { it.l }
    val t get() = words.minOf { it.t }
    val r get() = words.maxOf { it.r }
    val b get() = words.maxOf { it.b }
    val centerX get() = (l + r) / 2
    val centerY get() = (t + b) / 2
}

fun norm(s: String, ignoreCase: Boolean = true, ignorePunct: Boolean = false): String {
    var x = Normalizer.normalize(s, Normalizer.Form.NFC)
    if (ignoreCase) x = x.lowercase()
    if (ignorePunct) x = x.replace(Regex("\\p{P}"), " ")
    return x.replace(Regex("[\\s\\u00A0]+"), " ").trim()
}

fun similarity(a: String, b: String): Double {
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

fun find(
    lines: List<List<Word>>,
    target: String,
    mode: Mode,
    threshold: Double,
    ignoreCase: Boolean = true,
    ignorePunct: Boolean = false,
    minConfidence: Float = 0.45f
): List<Hit> {
    fun n(s: String) = norm(s, ignoreCase, ignorePunct)
    val t = n(target)
    if (t.isEmpty()) return emptyList()
    val targetTokenCount = t.split(" ").size

    return lines.filter { it.isNotEmpty() }.flatMap { line ->
        val whole = n(line.joinToString(" ") { it.text })
        when {
            whole == t -> listOf(Hit(1.0, line))
            mode == Mode.CONTAINS -> {
                val windowMatches = if (targetTokenCount <= line.size) {
                    line.windowed(targetTokenCount)
                        .filter { w -> n(w.joinToString(" ") { it.text }) == t }
                        .map { Hit(0.95, it) }
                } else {
                    emptyList()
                }
                if (windowMatches.isNotEmpty()) {
                    windowMatches
                } else if (whole.contains(t)) {
                    listOf(Hit(0.92, line))
                } else {
                    emptyList()
                }
            }
            mode == Mode.FUZZY && t.length >= 4 -> {
                val sim = similarity(whole, t)
                if (sim >= threshold) listOf(Hit(sim * 0.9, line)) else emptyList()
            }
            else -> emptyList()
        }
    }.filter { h ->
        // ML Kit may report 0f when confidence is unavailable for a token;
        // only reject tokens with an explicit low confidence score.
        h.words.all { it.conf <= 0f || it.conf >= minConfidence }
    }
}

/** Returns null when there is no candidate or two top candidates score too closely. */
fun pick(hits: List<Hit>): Hit? {
    val s = hits.sortedByDescending { it.score }
    return if (s.size > 1 && s[0].score - s[1].score < 0.03) null else s.firstOrNull()
}

class Gate(
    private val max: Int,
    private val cooldown: Long,
    private val preventRepeat: Boolean
) {
    private val count = mutableMapOf<String, Int>()
    private val held = mutableSetOf<String>()
    private var last: Long? = null

    fun visible(targets: Set<String>) {
        held.retainAll(targets)
    }

    fun allow(t: String, now: Long): Boolean {
        if (preventRepeat && t in held) return false
        if ((count[t] ?: 0) >= max) return false
        val prev = last
        return prev == null || now - prev >= cooldown
    }

    fun record(t: String, now: Long) {
        held.add(t)
        count[t] = (count[t] ?: 0) + 1
        last = now
    }

    fun reset() {
        count.clear()
        held.clear()
        last = null
    }
}
