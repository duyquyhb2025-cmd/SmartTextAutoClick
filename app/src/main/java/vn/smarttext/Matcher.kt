package vn.smarttext

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class Mode { EXACT, CONTAINS, FUZZY }

data class Target(
    val text: String,
    val on: Boolean = true,
    val cooldownMs: Long? = null,
    val maxClicks: Int? = null
)

data class Word(
    val text: String,
    val l: Int,
    val t: Int,
    val r: Int,
    val b: Int,
    val conf: Float = 1f
)

data class Hit(
    val score: Double,
    val words: List<Word>,
    val matchKind: Mode = Mode.EXACT,
    val regionName: String? = null
) {
    val l: Int get() = words.minOf { it.l }
    val t: Int get() = words.minOf { it.t }
    val r: Int get() = words.maxOf { it.r }
    val b: Int get() = words.maxOf { it.b }
    val centerX: Int get() = (l + r) / 2
    val centerY: Int get() = (t + b) / 2
    val width: Int get() = (r - l).coerceAtLeast(0)
    val height: Int get() = (b - t).coerceAtLeast(0)
    val area: Long get() = width.toLong() * height.toLong()
    val avgConfidence: Float
        get() {
            val scored = words.filter { it.conf > 0f }
            return if (scored.isEmpty()) 1f else scored.map { it.conf }.average().toFloat()
        }

    fun toPixelRect(): PixelRect = PixelRect(l, t, r, b)

    fun iou(other: Hit): Double {
        val il = max(l, other.l)
        val it = max(t, other.t)
        val ir = min(r, other.r)
        val ib = min(b, other.b)
        val iw = (ir - il).coerceAtLeast(0).toLong()
        val ih = (ib - it).coerceAtLeast(0).toLong()
        val inter = iw * ih
        if (inter == 0L) return 0.0
        val union = area + other.area - inter
        return if (union <= 0L) 0.0 else inter.toDouble() / union.toDouble()
    }
}

/** Pre-normalized representation of a target string to avoid repeating normalization every frame. */
data class CompiledTarget(
    val target: Target,
    val normalized: String,
    val tokens: List<String>,
    val compact: String
)

/** Caches [CompiledTarget] lists across frames while targets & normalization flags remain unchanged. */
class TargetCache {
    private var cachedKey: Int = 0
    private var cachedValid = false
    private var cachedTargets: List<CompiledTarget> = emptyList()

    @Synchronized
    fun get(
        targets: List<Target>,
        ignoreCase: Boolean,
        ignorePunct: Boolean
    ): List<CompiledTarget> {
        var key = 17
        key = 31 * key + ignoreCase.hashCode()
        key = 31 * key + ignorePunct.hashCode()
        for (t in targets) {
            key = 31 * key + t.text.hashCode()
            key = 31 * key + t.on.hashCode()
            key = 31 * key + (t.cooldownMs?.hashCode() ?: 0)
            key = 31 * key + (t.maxClicks ?: -1)
        }
        if (cachedValid && cachedKey == key) {
            return cachedTargets
        }
        val compiled = targets.asSequence()
            .filter { it.on && it.text.isNotBlank() }
            .mapNotNull { target ->
                val normalized = norm(target.text, ignoreCase, ignorePunct)
                if (normalized.isEmpty()) {
                    null
                } else {
                    CompiledTarget(
                        target = target,
                        normalized = normalized,
                        tokens = normalized.split(' '),
                        compact = normalized.replace(" ", "")
                    )
                }
            }
            .toList()
        cachedKey = key
        cachedTargets = compiled
        cachedValid = true
        return compiled
    }

    @Synchronized
    fun clear() {
        cachedValid = false
        cachedTargets = emptyList()
    }
}

data class TargetMatchOutcome(
    val selectedTarget: CompiledTarget?,
    val selectedHit: Hit?,
    val matchedByLine: Map<List<Word>, String>,
    val visibleTargetTexts: Set<String>,
    val ambiguousTargets: List<String>
)

private val PUNCT_REGEX = Regex("[\\p{P}\\p{S}]")
private val SPACE_REGEX = Regex("[\\s\\u00A0]+")

fun norm(s: String, ignoreCase: Boolean = true, ignorePunct: Boolean = false): String {
    var x = Normalizer.normalize(s, Normalizer.Form.NFC)
    if (ignoreCase) x = x.lowercase(Locale.ROOT)
    if (ignorePunct) x = PUNCT_REGEX.replace(x, " ")
    return SPACE_REGEX.replace(x, " ").trim()
}

/**
 * Reusable two-row Levenshtein edit distance buffer with early abort when
 * a row's minimum exceeds [maxAllowed]. Zero per-row heap allocations.
 */
class EditDistanceBuffer(initialCapacity: Int = 64) {
    private var prev = IntArray(initialCapacity.coerceAtLeast(16))
    private var curr = IntArray(initialCapacity.coerceAtLeast(16))

    fun distance(a: String, b: String, maxAllowed: Int = Int.MAX_VALUE): Int {
        if (a == b) return 0
        val n = a.length
        val m = b.length
        if (n == 0) return m
        if (m == 0) return n
        if (abs(n - m) > maxAllowed) return maxAllowed + 1

        // Keep shorter string along columns for smaller cache footprint
        val s1: String
        val s2: String
        if (n >= m) {
            s1 = a; s2 = b
        } else {
            s1 = b; s2 = a
        }
        val rows = s1.length
        val cols = s2.length
        if (curr.size < cols + 1) {
            val newSize = max(cols + 1, curr.size * 2)
            prev = IntArray(newSize)
            curr = IntArray(newSize)
        }
        for (j in 0..cols) prev[j] = j

        for (i in 1..rows) {
            curr[0] = i
            var rowMin = i
            val c1 = s1[i - 1]
            for (j in 1..cols) {
                val cost = if (c1 == s2[j - 1]) 0 else 1
                val insert = curr[j - 1] + 1
                val delete = prev[j] + 1
                val replace = prev[j - 1] + cost
                val best = min(min(insert, delete), replace)
                curr[j] = best
                if (best < rowMin) rowMin = best
            }
            if (rowMin > maxAllowed) return maxAllowed + 1
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[cols]
    }
}

private val threadLocalDist = ThreadLocal.withInitial { EditDistanceBuffer() }

fun similarity(a: String, b: String): Double {
    if (a == b) return 1.0
    if (a.isEmpty() || b.isEmpty()) return 0.0
    val maxLen = max(a.length, b.length)
    val dist = threadLocalDist.get()!!.distance(a, b)
    return 1.0 - dist.toDouble() / maxLen.toDouble()
}

private fun similarityWithThreshold(a: String, b: String, threshold: Double): Double {
    if (a == b) return 1.0
    if (a.isEmpty() || b.isEmpty()) return 0.0
    val maxLen = max(a.length, b.length)
    val maxAllowed = ((1.0 - threshold) * maxLen + 1e-9).toInt().coerceAtLeast(0)
    val dist = threadLocalDist.get()!!.distance(a, b, maxAllowed)
    if (dist > maxAllowed) return 0.0
    return 1.0 - dist.toDouble() / maxLen.toDouble()
}

/** Pre-normalized OCR line cached for a single frame so all targets reuse normalized tokens. */
class NormalizedLine(
    val words: List<Word>,
    val normWords: List<String>,
    val nonEmptyWords: List<Word>,
    val nonEmptyNorm: List<String>,
    val whole: String,
    val avgConf: Double
) {
    val isEmpty: Boolean get() = whole.isEmpty()

    companion object {
        fun from(words: List<Word>, ignoreCase: Boolean, ignorePunct: Boolean): NormalizedLine {
            val normWords = ArrayList<String>(words.size)
            val neWords = ArrayList<Word>(words.size)
            val neNorm = ArrayList<String>(words.size)
            val sb = StringBuilder()
            var confSum = 0.0
            var confCount = 0

            for (w in words) {
                val nw = norm(w.text, ignoreCase, ignorePunct)
                normWords.add(nw)
                if (nw.isNotEmpty()) {
                    neWords.add(w)
                    neNorm.add(nw)
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(nw)
                }
                if (w.conf > 0f) {
                    confSum += w.conf.toDouble()
                    confCount++
                }
            }

            return NormalizedLine(
                words = words,
                normWords = normWords,
                nonEmptyWords = neWords,
                nonEmptyNorm = neNorm,
                whole = sb.toString(),
                avgConf = if (confCount == 0) 1.0 else confSum / confCount.toDouble()
            )
        }
    }
}

private val threadLocalSb = ThreadLocal.withInitial { StringBuilder(64) }

private fun buildWindowNorm(tokens: List<String>, start: Int, count: Int): String {
    if (count == 1) return tokens[start]
    val sb = threadLocalSb.get()!!
    sb.setLength(0)
    for (k in 0 until count) {
        if (k > 0) sb.append(' ')
        sb.append(tokens[start + k])
    }
    return sb.toString()
}

private fun passesConfidence(words: List<Word>, minConfidence: Float): Boolean {
    // ML Kit may report 0f when confidence is unavailable for a token;
    // only reject tokens with an explicit low confidence score.
    return words.all { it.conf <= 0f || it.conf >= minConfidence }
}

private fun deduplicateHits(hits: List<Hit>, iouThreshold: Double = 0.5): List<Hit> {
    if (hits.size <= 1) return hits
    val sorted = hits.sortedWith(
        compareByDescending<Hit> { it.score }
            .thenBy { it.area }
    )
    val kept = mutableListOf<Hit>()
    for (candidate in sorted) {
        val overlaps = kept.any { existing -> existing.iou(candidate) >= iouThreshold }
        if (!overlaps) kept.add(candidate)
    }
    return kept
}

/**
 * Finds the smallest contiguous span of words in [line] whose normalized text contains [targetNorm].
 * Returns multiple non-overlapping spans if repeated within the same line.
 */
private fun findSmallestContainingSpans(
    line: List<Word>,
    normWords: List<String>,
    targetNorm: String,
    targetCompact: String,
    wholeNorm: String
): List<List<Word>> {
    if (line.isEmpty()) return emptyList()
    val hasNorm = wholeNorm.contains(targetNorm)
    val hasCompact = !hasNorm && targetCompact.length >= 2 && wholeNorm.replace(" ", "").contains(targetCompact)
    if (!hasNorm && !hasCompact) return emptyList()
    val result = mutableListOf<List<Word>>()
    val n = normWords.size

    // Fast path: check exact token spans starting at each index
    var start = 0
    while (start < n) {
        val sb = StringBuilder()
        var matchedEnd = -1
        for (end in start until n) {
            if (end > start) sb.append(' ')
            sb.append(normWords[end])
            val cur = sb.toString()
            if (cur.contains(targetNorm) || (targetCompact.length >= 2 && cur.replace(" ", "").contains(targetCompact))) {
                matchedEnd = end
                break
            }
        }
        if (matchedEnd == -1) break
        // Shrink from the left to get the tightest possible bounding box
        var tightStart = start
        while (tightStart < matchedEnd) {
            val sub = normWords.subList(tightStart + 1, matchedEnd + 1).joinToString(" ")
            val subMatches = sub.contains(targetNorm) ||
                (targetCompact.length >= 2 && sub.replace(" ", "").contains(targetCompact))
            if (subMatches) {
                tightStart++
            } else {
                break
            }
        }
        result.add(line.subList(tightStart, matchedEnd + 1))
        start = matchedEnd + 1
    }

    if (result.isEmpty() && wholeNorm.contains(targetNorm)) {
        result.add(line)
    }
    return result
}

fun findCompiled(
    lines: List<List<Word>>,
    compiled: CompiledTarget,
    mode: Mode,
    threshold: Double,
    ignoreCase: Boolean = true,
    ignorePunct: Boolean = false,
    minConfidence: Float = 0.45f,
    minTargetLength: Int = 1,
    regionName: String? = null
): List<Hit> {
    val normLines = lines.mapNotNull { l ->
        if (l.isEmpty()) null else NormalizedLine.from(l, ignoreCase, ignorePunct).takeIf { !it.isEmpty }
    }
    return findCompiledNormalized(
        lines = normLines,
        compiled = compiled,
        mode = mode,
        threshold = threshold,
        minConfidence = minConfidence,
        minTargetLength = minTargetLength,
        regionName = regionName
    )
}

fun findCompiledNormalized(
    lines: List<NormalizedLine>,
    compiled: CompiledTarget,
    mode: Mode,
    threshold: Double,
    minConfidence: Float = 0.45f,
    minTargetLength: Int = 1,
    regionName: String? = null
): List<Hit> {
    val t = compiled.normalized
    val tLen = t.length
    if (tLen == 0 || tLen < minTargetLength) return emptyList()
    val targetTokenCount = compiled.tokens.size
    val allHits = mutableListOf<Hit>()

    for (nl in lines) {
        if (nl.isEmpty) continue
        val whole = nl.whole
        val neWords = nl.nonEmptyWords
        val neNorm = nl.nonEmptyNorm
        val neSize = neNorm.size

        // Always prioritize exact whole-line match across all modes.
        if (whole == t) {
            if (passesConfidence(nl.words, minConfidence)) {
                allHits.add(Hit(1.0, nl.words, Mode.EXACT, regionName))
            }
            continue
        }

        val lineHits = mutableListOf<Hit>()
        when (mode) {
            Mode.EXACT -> {
                // Exact mode strictly matches the whole normalized line.
            }

            Mode.CONTAINS -> {
                var matchedWindow = false
                if (targetTokenCount <= neSize) {
                    var i = 0
                    while (i <= neSize - targetTokenCount) {
                        if (buildWindowNorm(neNorm, i, targetTokenCount) == t) {
                            val span = neWords.subList(i, i + targetTokenCount)
                            if (passesConfidence(span, minConfidence)) {
                                lineHits.add(Hit(0.96, span, Mode.CONTAINS, regionName))
                                matchedWindow = true
                            }
                            i += targetTokenCount
                        } else {
                            i++
                        }
                    }
                }

                if (!matchedWindow) {
                    val spans = findSmallestContainingSpans(nl.words, nl.normWords, t, compiled.compact, whole)
                    for (span in spans) {
                        if (passesConfidence(span, minConfidence)) {
                            lineHits.add(Hit(0.92, span, Mode.CONTAINS, regionName))
                        }
                    }
                }
            }

            Mode.FUZZY -> {
                // 1. Check exact contiguous word windows first (highest precision for short choices inside lines).
                if (targetTokenCount <= neSize) {
                    var i = 0
                    while (i <= neSize - targetTokenCount) {
                        if (buildWindowNorm(neNorm, i, targetTokenCount) == t) {
                            val span = neWords.subList(i, i + targetTokenCount)
                            if (passesConfidence(span, minConfidence)) {
                                lineHits.add(Hit(0.97, span, Mode.EXACT, regionName))
                            }
                            i += targetTokenCount
                        } else {
                            i++
                        }
                    }
                }

                // 2. Fuzzy window scan (only when target is long enough to avoid false positives on noise).
                val fuzzyMinLen = max(minTargetLength, 3)
                if (lineHits.isEmpty() && tLen >= fuzzyMinLen) {
                    // Check whole line first.
                    val wholeSim = similarityWithThreshold(whole, t, threshold)
                    if (wholeSim >= threshold && passesConfidence(nl.words, minConfidence)) {
                        val confFactor = (0.92 + 0.08 * nl.avgConf)
                        lineHits.add(Hit(wholeSim * 0.90 * confFactor, nl.words, Mode.FUZZY, regionName))
                    }

                    // Check relevant sliding word windows so targets embedded in longer sentences match.
                    val minWin = max(1, targetTokenCount - 1)
                    val maxWin = min(neSize, targetTokenCount + 1)
                    // Precompute prefix length bounds to reject mismatched window lengths before edit distance.
                    val maxAllowedEdits = ((1.0 - threshold) * tLen + 1e-9).toInt()
                    val minCharLen = (tLen - maxAllowedEdits).coerceAtLeast(1)
                    val maxCharLen = (tLen / threshold + 1e-9).toInt()

                    for (winSize in minWin..maxWin) {
                        if (winSize == neSize) continue // already evaluated as whole line
                        val limit = neSize - winSize
                        for (i in 0..limit) {
                            // Fast character length check without building a string
                            var winLen = winSize - 1 // spaces
                            for (k in 0 until winSize) winLen += neNorm[i + k].length
                            if (winLen < minCharLen || winLen > maxCharLen) continue

                            val winNorm = buildWindowNorm(neNorm, i, winSize)
                            val sim = similarityWithThreshold(winNorm, t, threshold)
                            if (sim >= threshold) {
                                val span = neWords.subList(i, i + winSize)
                                if (passesConfidence(span, minConfidence)) {
                                    // Confidence-aware scoring, slightly favoring exact token count match.
                                    val tokenBonus = if (winSize == targetTokenCount) 0.93 else 0.90
                                    val confFactor = (0.92 + 0.08 * span.avgConfidenceOrOne())
                                    lineHits.add(Hit(sim * tokenBonus * confFactor, span, Mode.FUZZY, regionName))
                                }
                            }
                        }
                    }
                }
            }
        }
        allHits.addAll(deduplicateHits(lineHits))
    }

    return deduplicateHits(allHits)
}

private fun List<Word>.avgConfidenceOrOne(): Double {
    var sum = 0.0
    var count = 0
    for (w in this) {
        if (w.conf > 0f) {
            sum += w.conf.toDouble()
            count++
        }
    }
    return if (count == 0) 1.0 else sum / count.toDouble()
}

fun find(
    lines: List<List<Word>>,
    target: String,
    mode: Mode,
    threshold: Double,
    ignoreCase: Boolean = true,
    ignorePunct: Boolean = false,
    minConfidence: Float = 0.45f,
    minTargetLength: Int = 1
): List<Hit> {
    val normalized = norm(target, ignoreCase, ignorePunct)
    if (normalized.isEmpty()) return emptyList()
    val compiled = CompiledTarget(
        target = Target(target),
        normalized = normalized,
        tokens = normalized.split(' '),
        compact = normalized.replace(" ", "")
    )
    return findCompiled(
        lines = lines,
        compiled = compiled,
        mode = mode,
        threshold = threshold,
        ignoreCase = ignoreCase,
        ignorePunct = ignorePunct,
        minConfidence = minConfidence,
        minTargetLength = minTargetLength
    )
}

/**
 * Returns null when there is no candidate or (when [rejectAmbiguous] is true)
 * two non-overlapping top candidates score too closely.
 */
fun pick(
    hits: List<Hit>,
    rejectAmbiguous: Boolean = true,
    ambiguityMargin: Double = 0.03
): Hit? {
    val deduped = deduplicateHits(hits).sortedWith(
        compareByDescending<Hit> { it.score }
            .thenByDescending { it.matchKind == Mode.EXACT }
            .thenBy { it.area }
    )
    if (deduped.isEmpty()) return null
    if (rejectAmbiguous && deduped.size > 1 && deduped[0].score - deduped[1].score < ambiguityMargin) {
        return null
    }
    return deduped.first()
}

/**
 * Evaluates all compiled targets against the OCR lines, returning line annotations
 * plus the highest-priority unambiguous allowed target match.
 */
fun evaluateTargets(
    lines: List<List<Word>>,
    compiledTargets: List<CompiledTarget>,
    cfg: Config,
    gate: Gate,
    nowMs: Long,
    regionName: String? = null
): TargetMatchOutcome {
    if (compiledTargets.isEmpty() || lines.isEmpty()) {
        return TargetMatchOutcome(null, null, emptyMap(), emptySet(), emptyList())
    }

    val normLines = ArrayList<NormalizedLine>(lines.size)
    for (line in lines) {
        if (line.isEmpty()) continue
        val nl = NormalizedLine.from(line, cfg.ignoreCase, cfg.ignorePunct)
        if (!nl.isEmpty) normLines.add(nl)
    }
    if (normLines.isEmpty()) {
        return TargetMatchOutcome(null, null, emptyMap(), emptySet(), emptyList())
    }

    val matchedByLine = mutableMapOf<List<Word>, String>()
    val visibleTargets = mutableSetOf<String>()
    val ambiguousTargets = mutableListOf<String>()

    data class Candidate(val compiled: CompiledTarget, val hit: Hit)
    val candidates = mutableListOf<Candidate>()

    for (ct in compiledTargets) {
        val hits = findCompiledNormalized(
            lines = normLines,
            compiled = ct,
            mode = cfg.mode,
            threshold = cfg.threshold.toDouble(),
            minConfidence = cfg.minConfidence,
            minTargetLength = cfg.minTargetLength,
            regionName = regionName
        )
        if (hits.isEmpty()) continue
        visibleTargets.add(ct.target.text)

        for (hit in hits) {
            val ownerLine = lines.firstOrNull { l -> l.any { it in hit.words } }
            if (ownerLine != null && ownerLine !in matchedByLine) {
                matchedByLine[ownerLine] = ct.target.text
            }
        }

        val chosen = pick(hits, cfg.rejectAmbiguous, cfg.ambiguityMargin.toDouble())
        if (chosen == null) {
            ambiguousTargets.add(ct.target.text)
            continue
        }
        if (!gate.allow(ct.target.text, nowMs, ct.target.cooldownMs, ct.target.maxClicks)) {
            continue
        }
        candidates.add(Candidate(ct, chosen))
    }

    val ranked = candidates.sortedWith(
        compareByDescending<Candidate> { it.hit.matchKind == Mode.EXACT }
            .thenByDescending { it.hit.score }
            .thenByDescending { it.hit.avgConfidence }
    )

    val winner = when {
        ranked.isEmpty() -> null
        cfg.rejectAmbiguous &&
            ranked.size > 1 &&
            ranked[0].hit.matchKind == ranked[1].hit.matchKind &&
            ranked[0].hit.score - ranked[1].hit.score < cfg.ambiguityMargin.toDouble() &&
            ranked[0].hit.iou(ranked[1].hit) < 0.5 -> {
            ambiguousTargets.add("${ranked[0].compiled.target.text} / ${ranked[1].compiled.target.text}")
            null
        }
        else -> ranked.first()
    }

    return TargetMatchOutcome(
        selectedTarget = winner?.compiled,
        selectedHit = winner?.hit,
        matchedByLine = matchedByLine,
        visibleTargetTexts = visibleTargets,
        ambiguousTargets = ambiguousTargets
    )
}

/**
 * Thread-safe click gate enforcing duplicate prevention, per-target cooldowns,
 * per-target click limits, live limit updates, and single unresolved-click locking.
 */
class Gate(
    @Volatile private var max: Int,
    @Volatile private var cooldown: Long,
    @Volatile private var preventRepeat: Boolean
) {
    private val count = mutableMapOf<String, Int>()
    private val held = mutableSetOf<String>()
    private val lastByTarget = mutableMapOf<String, Long>()
    private var inFlightTarget: String? = null

    @Synchronized
    fun updateLimits(max: Int, cooldown: Long, preventRepeat: Boolean) {
        this.max = max.coerceAtLeast(1)
        this.cooldown = cooldown.coerceAtLeast(0L)
        this.preventRepeat = preventRepeat
    }

    @Synchronized
    fun visible(targets: Set<String>) {
        held.retainAll(targets)
    }

    @Synchronized
    fun allow(
        t: String,
        now: Long,
        targetCooldownMs: Long? = null,
        targetMaxClicks: Int? = null
    ): Boolean {
        if (inFlightTarget != null) return false
        if (preventRepeat && t in held) return false
        val limit = (targetMaxClicks ?: max).coerceAtLeast(1)
        if ((count[t] ?: 0) >= limit) return false
        val cd = (targetCooldownMs ?: cooldown).coerceAtLeast(0L)
        val prev = lastByTarget[t]
        return prev == null || now - prev >= cd
    }

    @Synchronized
    fun tryBeginClick(
        t: String,
        now: Long,
        targetCooldownMs: Long? = null,
        targetMaxClicks: Int? = null
    ): Boolean {
        if (!allow(t, now, targetCooldownMs, targetMaxClicks)) return false
        inFlightTarget = t
        return true
    }

    @Synchronized
    fun endClick(t: String, succeeded: Boolean, now: Long) {
        if (inFlightTarget == t) {
            inFlightTarget = null
        }
        if (succeeded) {
            held.add(t)
            count[t] = (count[t] ?: 0) + 1
            lastByTarget[t] = now
        }
    }

    @Synchronized
    fun record(t: String, now: Long) {
        held.add(t)
        count[t] = (count[t] ?: 0) + 1
        lastByTarget[t] = now
    }

    @Synchronized
    fun clickCount(t: String): Int = count[t] ?: 0

    @Synchronized
    fun reset() {
        count.clear()
        held.clear()
        lastByTarget.clear()
        inFlightTarget = null
    }
}
