package vn.smarttext

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Config(
    val targets: List<Target> = emptyList(),
    val mode: Mode = Mode.EXACT,
    val threshold: Float = 0.85f,
    val interval: Long = 1000,
    val delay: Long = 500,
    val cooldown: Long = 3000,
    val max: Int = 5,
    val ignoreCase: Boolean = true,
    val ignorePunct: Boolean = false,
    val preventRepeat: Boolean = true,
    val pauseAfter: Boolean = false
)

private val Context.store by preferencesDataStore("config")
private val KEY = stringPreferencesKey("json")

suspend fun Context.loadConfig(): Config = runCatching {
    val raw = store.data.first()[KEY] ?: return@runCatching Config()
    val j = JSONObject(raw)
    val a = j.optJSONArray("targets") ?: JSONArray()
    val targets = List(a.length()) { idx ->
        val obj = a.optJSONObject(idx) ?: JSONObject()
        Target(obj.optString("t", ""), obj.optBoolean("on", true))
    }
    val mode = runCatching { Mode.valueOf(j.optString("mode", Mode.EXACT.name)) }
        .getOrDefault(Mode.EXACT)
    Config(
        targets = targets,
        mode = mode,
        threshold = j.optDouble("th", 0.85).toFloat().coerceIn(0.70f, 1.0f),
        interval = j.optLong("int", 1000L).coerceIn(300L, 5000L),
        delay = j.optLong("delay", 500L).coerceIn(0L, 3000L),
        cooldown = j.optLong("cool", 3000L).coerceIn(500L, 30000L),
        max = j.optInt("max", 5).coerceIn(1, 50),
        ignoreCase = j.optBoolean("case", true),
        ignorePunct = j.optBoolean("punct", false),
        preventRepeat = j.optBoolean("rep", true),
        pauseAfter = j.optBoolean("pause", false)
    )
}.getOrElse { Config() }

suspend fun Context.save(c: Config) {
    val a = JSONArray()
    c.targets.forEach { t ->
        a.put(JSONObject().put("t", t.text).put("on", t.on))
    }
    val j = JSONObject()
        .put("targets", a)
        .put("mode", c.mode.name)
        .put("th", c.threshold.toDouble())
        .put("int", c.interval)
        .put("delay", c.delay)
        .put("cool", c.cooldown)
        .put("max", c.max)
        .put("case", c.ignoreCase)
        .put("punct", c.ignorePunct)
        .put("rep", c.preventRepeat)
        .put("pause", c.pauseAfter)
    store.edit { it[KEY] = j.toString() }
}

data class OcrLineItem(
    val text: String,
    val x: Int,
    val y: Int,
    val matchedTarget: String? = null
)

object Live {
    val running = MutableStateFlow(false)
    val accessibilityOn = MutableStateFlow(false)
    val ocr = MutableStateFlow(emptyList<OcrLineItem>())
    val history = MutableStateFlow(emptyList<String>())

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun log(s: String) {
        val stamp = timeFmt.format(Date())
        history.update { (listOf("[$stamp] $s") + it).take(100) }
    }

    fun clearHistory() {
        history.value = emptyList()
    }
}
