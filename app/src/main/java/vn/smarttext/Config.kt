package vn.smarttext

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

enum class ScanPreset(
    val label: String,
    val intervalMs: Long?,
    val delayMs: Long?,
    val cooldownMs: Long?,
    val adaptive: Boolean?,
    val fastOcrScale: Float?,
    val minConfidence: Float?,
    val threshold: Float?
) {
    ULTRA_FAST("Siêu nhanh", 80L, 0L, 200L, true, 0.75f, 0.40f, 0.82f),
    FAST("Nhanh", 150L, 0L, 300L, true, 0.85f, 0.45f, 0.85f),
    BALANCED("Cân bằng", 200L, 0L, 300L, true, 1.0f, 0.50f, 0.85f),
    HIGH_ACCURACY("Chính xác cao", 400L, 100L, 500L, false, 1.0f, 0.60f, 0.90f),
    CUSTOM("Tùy chỉnh", null, null, null, null, null, null, null);

    fun applyTo(cfg: Config): Config {
        if (this == CUSTOM) return cfg.copy(preset = CUSTOM)
        return cfg.copy(
            preset = this,
            interval = intervalMs ?: cfg.interval,
            delay = delayMs ?: cfg.delay,
            cooldown = cooldownMs ?: cfg.cooldown,
            adaptiveScanning = adaptive ?: cfg.adaptiveScanning,
            fastOcrScale = fastOcrScale ?: cfg.fastOcrScale,
            minConfidence = minConfidence ?: cfg.minConfidence,
            threshold = threshold ?: cfg.threshold
        )
    }
}

data class Config(
    val targets: List<Target> = emptyList(),
    val mode: Mode = Mode.EXACT,
    val threshold: Float = 0.85f,
    val minConfidence: Float = 0.45f,
    val minTargetLength: Int = 2,
    val rejectAmbiguous: Boolean = true,
    val ambiguityMargin: Float = 0.03f,
    val interval: Long = 200L,
    val delay: Long = 0L,
    val cooldown: Long = 300L,
    val max: Int = 5,
    val ignoreCase: Boolean = true,
    val ignorePunct: Boolean = false,
    val preventRepeat: Boolean = true,
    val pauseAfter: Boolean = false,
    val adaptiveScanning: Boolean = true,
    val fastOcrScale: Float = 1.0f,
    val preset: ScanPreset = ScanPreset.BALANCED,
    val useRegions: Boolean = false,
    val scanRegions: List<ScanRegion> = emptyList()
) {
    /** Key identifying matching/scanning parameters whose change requires invalidating frame cache. */
    fun scanSignatureKey(): Int {
        var h = 17
        h = 31 * h + targets.hashCode()
        h = 31 * h + mode.hashCode()
        h = 31 * h + threshold.hashCode()
        h = 31 * h + minConfidence.hashCode()
        h = 31 * h + minTargetLength
        h = 31 * h + rejectAmbiguous.hashCode()
        h = 31 * h + ambiguityMargin.hashCode()
        h = 31 * h + ignoreCase.hashCode()
        h = 31 * h + ignorePunct.hashCode()
        h = 31 * h + fastOcrScale.hashCode()
        h = 31 * h + useRegions.hashCode()
        h = 31 * h + scanRegions.hashCode()
        return h
    }

    fun sanitized(): Config = copy(
        threshold = threshold.coerceIn(0.60f, 1.0f),
        minConfidence = minConfidence.coerceIn(0.10f, 1.0f),
        minTargetLength = minTargetLength.coerceIn(1, 20),
        ambiguityMargin = ambiguityMargin.coerceIn(0.01f, 0.20f),
        interval = interval.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS),
        delay = delay.coerceIn(MIN_DELAY_MS, MAX_DELAY_MS),
        cooldown = cooldown.coerceIn(MIN_COOLDOWN_MS, MAX_COOLDOWN_MS),
        max = max.coerceIn(1, 50),
        fastOcrScale = fastOcrScale.coerceIn(0.5f, 1.0f),
        scanRegions = scanRegions.map { it.normalized() }
    )

    companion object {
        const val MIN_INTERVAL_MS = 50L
        const val MAX_INTERVAL_MS = 5000L
        const val DEFAULT_INTERVAL_MS = 200L

        const val MIN_DELAY_MS = 0L
        const val MAX_DELAY_MS = 3000L
        const val DEFAULT_DELAY_MS = 0L

        const val MIN_COOLDOWN_MS = 0L
        const val MAX_COOLDOWN_MS = 10000L
        const val DEFAULT_COOLDOWN_MS = 300L
    }
}

private val Context.store by preferencesDataStore("config")
private val KEY = stringPreferencesKey("json")

/**
 * In-memory reactive single source of truth for live configuration updates across
 * MainActivity and CaptureService, backed by DataStore persistence.
 */
object ConfigStore {
    private val _config = MutableStateFlow(Config())
    val config: StateFlow<Config> = _config.asStateFlow()

    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    private val versionCounter = AtomicLong(0L)

    @Volatile
    private var loadedFromDisk = false

    val current: Config get() = _config.value

    suspend fun ensureLoaded(context: Context): Config {
        if (loadedFromDisk) return _config.value
        val loaded = context.loadConfig()
        loadedFromDisk = true
        _config.value = loaded
        _version.value = versionCounter.incrementAndGet()
        return loaded
    }

    fun update(newConfig: Config) {
        val safe = newConfig.sanitized()
        _config.value = safe
        loadedFromDisk = true
        _version.value = versionCounter.incrementAndGet()
    }

    suspend fun save(context: Context, c: Config) {
        val safe = c.sanitized()
        context.save(safe)
    }
}

suspend fun Context.loadConfig(): Config = runCatching {
    val raw = store.data.first()[KEY] ?: return@runCatching Config()
    val j = JSONObject(raw)

    val a = j.optJSONArray("targets") ?: JSONArray()
    val targets = List(a.length()) { idx ->
        val obj = a.optJSONObject(idx) ?: JSONObject()
        Target(
            text = obj.optString("t", ""),
            on = obj.optBoolean("on", true),
            cooldownMs = if (obj.has("cd") && !obj.isNull("cd")) obj.optLong("cd").coerceIn(0L, Config.MAX_COOLDOWN_MS) else null,
            maxClicks = if (obj.has("max") && !obj.isNull("max")) obj.optInt("max").coerceIn(1, 50) else null
        )
    }

    val ra = j.optJSONArray("regions") ?: JSONArray()
    val regions = List(ra.length()) { idx ->
        val obj = ra.optJSONObject(idx) ?: JSONObject()
        ScanRegion(
            id = obj.optString("id", "r_$idx"),
            name = obj.optString("name", "Vùng ${idx + 1}"),
            left = obj.optDouble("l", 0.0).toFloat(),
            top = obj.optDouble("t", 0.0).toFloat(),
            right = obj.optDouble("r", 1.0).toFloat(),
            bottom = obj.optDouble("b", 1.0).toFloat(),
            enabled = obj.optBoolean("on", true)
        ).normalized()
    }

    val mode = runCatching { Mode.valueOf(j.optString("mode", Mode.EXACT.name)) }
        .getOrDefault(Mode.EXACT)
    val preset = runCatching { ScanPreset.valueOf(j.optString("preset", ScanPreset.BALANCED.name)) }
        .getOrDefault(ScanPreset.BALANCED)

    Config(
        targets = targets,
        mode = mode,
        threshold = j.optDouble("th", 0.85).toFloat(),
        minConfidence = j.optDouble("conf", 0.45).toFloat(),
        minTargetLength = j.optInt("minLen", 2),
        rejectAmbiguous = j.optBoolean("rejAmb", true),
        ambiguityMargin = j.optDouble("ambMargin", 0.03).toFloat(),
        interval = j.optLong("int", Config.DEFAULT_INTERVAL_MS),
        delay = j.optLong("delay", Config.DEFAULT_DELAY_MS),
        cooldown = j.optLong("cool", Config.DEFAULT_COOLDOWN_MS),
        max = j.optInt("max", 5),
        ignoreCase = j.optBoolean("case", true),
        ignorePunct = j.optBoolean("punct", false),
        preventRepeat = j.optBoolean("rep", true),
        pauseAfter = j.optBoolean("pause", false),
        adaptiveScanning = j.optBoolean("adaptive", true),
        fastOcrScale = j.optDouble("scale", 1.0).toFloat(),
        preset = preset,
        useRegions = j.optBoolean("useRegions", false),
        scanRegions = regions
    ).sanitized()
}.getOrElse { Config() }

suspend fun Context.save(c: Config) {
    val safe = c.sanitized()
    val a = JSONArray()
    safe.targets.forEach { t ->
        val obj = JSONObject()
            .put("t", t.text)
            .put("on", t.on)
        if (t.cooldownMs != null) obj.put("cd", t.cooldownMs)
        if (t.maxClicks != null) obj.put("max", t.maxClicks)
        a.put(obj)
    }

    val ra = JSONArray()
    safe.scanRegions.forEach { r ->
        ra.put(
            JSONObject()
                .put("id", r.id)
                .put("name", r.name)
                .put("l", r.left.toDouble())
                .put("t", r.top.toDouble())
                .put("r", r.right.toDouble())
                .put("b", r.bottom.toDouble())
                .put("on", r.enabled)
        )
    }

    val j = JSONObject()
        .put("targets", a)
        .put("regions", ra)
        .put("mode", safe.mode.name)
        .put("preset", safe.preset.name)
        .put("th", safe.threshold.toDouble())
        .put("conf", safe.minConfidence.toDouble())
        .put("minLen", safe.minTargetLength)
        .put("rejAmb", safe.rejectAmbiguous)
        .put("ambMargin", safe.ambiguityMargin.toDouble())
        .put("int", safe.interval)
        .put("delay", safe.delay)
        .put("cool", safe.cooldown)
        .put("max", safe.max)
        .put("case", safe.ignoreCase)
        .put("punct", safe.ignorePunct)
        .put("rep", safe.preventRepeat)
        .put("pause", safe.pauseAfter)
        .put("adaptive", safe.adaptiveScanning)
        .put("scale", safe.fastOcrScale.toDouble())
        .put("useRegions", safe.useRegions)
    store.edit { it[KEY] = j.toString() }
}

data class OcrLineItem(
    val text: String,
    val x: Int,
    val y: Int,
    val matchedTarget: String? = null,
    val regionName: String? = null,
    val confidence: Float = 0f
)

object Live {
    val running = MutableStateFlow(false)
    val accessibilityOn = MutableStateFlow(false)
    val statusText = MutableStateFlow("Đã dừng")
    val currentTarget = MutableStateFlow<String?>(null)
    val ocr = MutableStateFlow(emptyList<OcrLineItem>())
    val history = MutableStateFlow(emptyList<String>())
    val metrics = MutableStateFlow(PipelineMetrics())
    val regionPickerActive = MutableStateFlow(false)

    private val timeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    fun log(s: String) {
        val stamp = LocalTime.now().format(timeFmt)
        history.update { (listOf("[$stamp] $s") + it).take(120) }
    }

    fun clearHistory() {
        history.value = emptyList()
    }
}
