package vn.smarttext

import android.Manifest
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

private val PurplePrimary = Color(0xFF6750A4)
private val PurpleContainer = Color(0xFFEADDFF)
private val OnPurpleContainer = Color(0xFF21005D)
private val SoftLavenderSurface = Color(0xFFF3EDF7)
private val CrispWhite = Color(0xFFFFFFFF)
private val ActiveGreen = Color(0xFF137333)
private val ActiveGreenBg = Color(0xFFE6F4EA)
private val AlertRed = Color(0xFFD93025)
private val ErrorText = Color(0xFFB3261E)

private val SmartTextColorScheme = lightColorScheme(
    primary = PurplePrimary,
    onPrimary = CrispWhite,
    primaryContainer = PurpleContainer,
    onPrimaryContainer = OnPurpleContainer,
    secondary = Color(0xFF625B71),
    onSecondary = CrispWhite,
    secondaryContainer = Color(0xFFE8DEF8),
    onSecondaryContainer = Color(0xFF1D192B),
    background = Color(0xFFFEF7FF),
    onBackground = Color(0xFF1D1B20),
    surface = CrispWhite,
    onSurface = Color(0xFF1D1B20),
    surfaceVariant = SoftLavenderSurface,
    onSurfaceVariant = Color(0xFF49454F)
)

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = SmartTextColorScheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    DashboardScreen()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Live.accessibilityOn.value = ClickService.instance != null
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun DashboardScreen() {
        var loaded by remember { mutableStateOf(false) }
        val c by ConfigStore.config.collectAsState()

        LaunchedEffect(Unit) {
            ConfigStore.ensureLoaded(applicationContext)
            loaded = true
        }
        if (!loaded) return

        // Debounce DataStore disk writes while dragging sliders; in-memory StateFlow updates immediately.
        LaunchedEffect(c) {
            delay(250)
            ConfigStore.save(applicationContext, c)
        }

        fun updateCfg(transform: (Config) -> Config) {
            ConfigStore.update(transform(ConfigStore.current))
        }

        val running by Live.running.collectAsState()
        val accessibilityOn by Live.accessibilityOn.collectAsState()
        val statusText by Live.statusText.collectAsState()
        val currentTarget by Live.currentTarget.collectAsState()
        val metrics by Live.metrics.collectAsState()
        val ocr by Live.ocr.collectAsState()
        val history by Live.history.collectAsState()

        var expandedTargetIdx by remember { mutableStateOf<Int?>(null) }
        var expandedRegionIdx by remember { mutableStateOf<Int?>(null) }

        val mgr = getSystemService(MediaProjectionManager::class.java)
        val captureLauncher = rememberLauncherForActivityResult(StartActivityForResult()) { res ->
            val data = res.data
            if (res.resultCode == RESULT_OK && data != null) {
                val svcIntent = Intent(this, CaptureService::class.java)
                    .putExtra("code", res.resultCode)
                    .putExtra("data", data)
                if (Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(svcIntent)
                } else {
                    startService(svcIntent)
                }
            } else {
                Live.log("Chưa cấp quyền chụp màn hình")
            }
        }

        val notifyLauncher = rememberLauncherForActivityResult(RequestPermission()) {}
        LaunchedEffect(Unit) {
            if (Build.VERSION.SDK_INT >= 33) {
                notifyLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Text(
                    text = "SmartText AutoClick",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = PurplePrimary
                )
            }

            // Status & Primary Action Card
            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (running) ActiveGreenBg else MaterialTheme.colorScheme.surfaceVariant
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = if (running) "● $statusText" else "○ Đã dừng",
                            style = MaterialTheme.typography.titleMedium,
                            color = if (running) ActiveGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (running && currentTarget != null) {
                            Text(
                                text = "Mục tiêu hiện tại: \"$currentTarget\"",
                                style = MaterialTheme.typography.bodySmall,
                                color = ActiveGreen,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        Text(
                            text = "Trợ năng: ${if (accessibilityOn) "Đã bật" else "Chưa bật"}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (accessibilityOn) ActiveGreen else ErrorText
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    when {
                                        running -> stopService(Intent(this@MainActivity, CaptureService::class.java))
                                        !accessibilityOn -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                        else -> {
                                            val intent = if (Build.VERSION.SDK_INT >= 34) {
                                                mgr.createScreenCaptureIntent(
                                                    MediaProjectionConfig.createConfigForDefaultDisplay()
                                                )
                                            } else {
                                                mgr.createScreenCaptureIntent()
                                            }
                                            captureLauncher.launch(intent)
                                        }
                                    }
                                },
                                colors = if (running) {
                                    ButtonDefaults.buttonColors(containerColor = AlertRed)
                                } else {
                                    ButtonDefaults.buttonColors()
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    when {
                                        running -> "DỪNG NGAY"
                                        !accessibilityOn -> "BẬT TRỢ NĂNG"
                                        else -> "BẮT ĐẦU"
                                    }
                                )
                            }
                            if (accessibilityOn && !running) {
                                OutlinedButton(
                                    onClick = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                                ) {
                                    Text("Cài đặt")
                                }
                            }
                        }
                        Text(
                            text = "Cấu hình áp dụng trực tiếp ngay khi đang quét (không cần khởi động lại).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Real-time Performance Telemetry Card
            item {
                MetricsCard(metrics = metrics, running = running)
            }

            // Target Text List
            item {
                Text(
                    "Từ khóa mục tiêu (${c.targets.count { it.on && it.text.isNotBlank() }})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }

            itemsIndexed(c.targets) { i, t ->
                fun updateTarget(updated: Target) {
                    updateCfg { cur ->
                        val next = cur.targets.toMutableList()
                        if (i in next.indices) next[i] = updated
                        cur.copy(targets = next)
                    }
                }
                val isExpanded = expandedTargetIdx == i
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Checkbox(
                                checked = t.on,
                                onCheckedChange = { updateTarget(t.copy(on = it)) }
                            )
                            OutlinedTextField(
                                value = t.text,
                                onValueChange = { updateTarget(t.copy(text = it)) },
                                placeholder = { Text("Ví dụ: Đáp án A, Tiếp tục...") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(2.dp))
                            TextButton(
                                onClick = { expandedTargetIdx = if (isExpanded) null else i }
                            ) {
                                Text(if (isExpanded) "Ẩn" else "Riêng")
                            }
                            TextButton(
                                onClick = {
                                    expandedTargetIdx = null
                                    updateCfg { cur ->
                                        cur.copy(targets = cur.targets.filterIndexed { j, _ -> j != i })
                                    }
                                }
                            ) {
                                Text("Xóa", color = AlertRed)
                            }
                        }
                        if (isExpanded) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, end = 8.dp, bottom = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = t.cooldownMs?.toString() ?: "",
                                    onValueChange = { raw ->
                                        val parsed = raw.filter(Char::isDigit).toLongOrNull()
                                            ?.coerceIn(0L, Config.MAX_COOLDOWN_MS)
                                        updateTarget(t.copy(cooldownMs = parsed))
                                    },
                                    label = { Text("Giãn cách riêng (ms)") },
                                    placeholder = { Text("${c.cooldown}") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = t.maxClicks?.toString() ?: "",
                                    onValueChange = { raw ->
                                        val parsed = raw.filter(Char::isDigit).toIntOrNull()
                                            ?.coerceIn(1, 50)
                                        updateTarget(t.copy(maxClicks = parsed))
                                    },
                                    label = { Text("Tối đa riêng") },
                                    placeholder = { Text("${c.max}") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }

            item {
                OutlinedButton(
                    onClick = { updateCfg { cur -> cur.copy(targets = cur.targets + Target("")) } },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("+ Thêm từ khóa")
                }
            }

            // Smart Region Scanning Section
            item {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Text(
                    "Vùng quét màn hình",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                ToggleRow("Chỉ quét trong vùng đã chọn", c.useRegions) {
                    updateCfg { cur -> cur.copy(useRegions = it) }
                }
                if (c.useRegions) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Button(
                            onClick = {
                                val svc = ClickService.instance
                                if (svc == null) {
                                    Live.log("Cần bật Trợ năng để chọn vùng trên màn hình")
                                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                } else {
                                    moveTaskToBack(true)
                                    svc.showRegionPicker(
                                        onSaved = { newRegion ->
                                            ConfigStore.update(
                                                ConfigStore.current.copy(
                                                    useRegions = true,
                                                    scanRegions = ConfigStore.current.scanRegions + newRegion
                                                )
                                            )
                                            Live.log(
                                                "Đã lưu vùng '${newRegion.name}' " +
                                                    "(${(newRegion.left * 100).roundToInt()}%–${(newRegion.right * 100).roundToInt()}% x " +
                                                    "${(newRegion.top * 100).roundToInt()}%–${(newRegion.bottom * 100).roundToInt()}%)"
                                            )
                                        }
                                    )
                                }
                            }
                        ) {
                            Text("Kéo chọn trên màn hình")
                        }
                        OutlinedButton(onClick = {
                            val r = ScanRegion("r_${System.currentTimeMillis()}", "Nửa dưới (Đáp án)", 0.04f, 0.45f, 0.96f, 0.95f)
                            updateCfg { cur -> cur.copy(scanRegions = cur.scanRegions + r) }
                        }) { Text("+ Nửa dưới") }
                        OutlinedButton(onClick = {
                            val r = ScanRegion("r_${System.currentTimeMillis()}", "Giữa màn hình", 0.05f, 0.25f, 0.95f, 0.75f)
                            updateCfg { cur -> cur.copy(scanRegions = cur.scanRegions + r) }
                        }) { Text("+ Giữa") }
                        OutlinedButton(onClick = {
                            val r = ScanRegion("r_${System.currentTimeMillis()}", "Nửa trên", 0.04f, 0.06f, 0.96f, 0.50f)
                            updateCfg { cur -> cur.copy(scanRegions = cur.scanRegions + r) }
                        }) { Text("+ Nửa trên") }
                    }
                    if (c.scanRegions.isEmpty()) {
                        Text(
                            "Chưa có vùng nào — tự động dùng toàn màn hình.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (c.useRegions) {
                itemsIndexed(c.scanRegions) { i, reg ->
                    fun updateRegion(updated: ScanRegion) {
                        updateCfg { cur ->
                            val next = cur.scanRegions.toMutableList()
                            if (i in next.indices) next[i] = updated.normalized()
                            cur.copy(scanRegions = next)
                        }
                    }
                    val expanded = expandedRegionIdx == i
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Checkbox(
                                    checked = reg.enabled,
                                    onCheckedChange = { updateRegion(reg.copy(enabled = it)) }
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(reg.name, fontWeight = FontWeight.Medium)
                                    Text(
                                        "X: ${(reg.left * 100).roundToInt()}%–${(reg.right * 100).roundToInt()}%  •  " +
                                            "Y: ${(reg.top * 100).roundToInt()}%–${(reg.bottom * 100).roundToInt()}%",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(onClick = { expandedRegionIdx = if (expanded) null else i }) {
                                    Text(if (expanded) "Ẩn" else "Chỉnh")
                                }
                                TextButton(onClick = {
                                    expandedRegionIdx = null
                                    updateCfg { cur ->
                                        cur.copy(scanRegions = cur.scanRegions.filterIndexed { j, _ -> j != i })
                                    }
                                }) {
                                    Text("Xóa", color = AlertRed)
                                }
                            }
                            if (expanded) {
                                NumSlider("Trái (%)", reg.left * 100f, 0f..95f) {
                                    updateRegion(reg.copy(left = it / 100f))
                                }
                                NumSlider("Trên (%)", reg.top * 100f, 0f..95f) {
                                    updateRegion(reg.copy(top = it / 100f))
                                }
                                NumSlider("Phải (%)", reg.right * 100f, 5f..100f) {
                                    updateRegion(reg.copy(right = it / 100f))
                                }
                                NumSlider("Dưới (%)", reg.bottom * 100f, 5f..100f) {
                                    updateRegion(reg.copy(bottom = it / 100f))
                                }
                            }
                        }
                    }
                }
            }

            // Matching Mode, Presets & Sliders
            item {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Text(
                    "Chế độ khớp",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Mode.entries.forEach { m ->
                        FilterChip(
                            selected = c.mode == m,
                            onClick = { updateCfg { cur -> cur.copy(mode = m) } },
                            label = { Text(m.name) }
                        )
                    }
                }

                Spacer(Modifier.padding(top = 4.dp))
                Text(
                    "Chế độ tốc độ OCR",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ScanPreset.entries.forEach { preset ->
                        FilterChip(
                            selected = c.preset == preset,
                            onClick = { updateCfg { cur -> preset.applyTo(cur) } },
                            label = { Text(preset.label) }
                        )
                    }
                }

                ToggleRow("Quét thích ứng (bỏ qua khung không đổi)", c.adaptiveScanning) {
                    updateCfg { cur -> cur.copy(adaptiveScanning = it, preset = ScanPreset.CUSTOM) }
                }
                NumSlider("Tỷ lệ ảnh OCR (%)", c.fastOcrScale * 100f, 50f..100f) {
                    updateCfg { cur -> cur.copy(fastOcrScale = it / 100f, preset = ScanPreset.CUSTOM) }
                }
                NumSlider("Độ tin cậy OCR tối thiểu (%)", c.minConfidence * 100f, 10f..100f) {
                    updateCfg { cur -> cur.copy(minConfidence = it / 100f, preset = ScanPreset.CUSTOM) }
                }
                NumSlider("Ngưỡng tương đồng (%)", c.threshold * 100f, 60f..100f) {
                    updateCfg { cur -> cur.copy(threshold = it / 100f, preset = ScanPreset.CUSTOM) }
                }
                NumSlider("Độ dài từ khóa tối thiểu", c.minTargetLength.toFloat(), 1f..20f) {
                    updateCfg { cur -> cur.copy(minTargetLength = it.roundToInt()) }
                }
                NumSlider("Chu kỳ quét (ms)", c.interval.toFloat(), 50f..5000f) {
                    updateCfg { cur -> cur.copy(interval = it.roundToInt().toLong(), preset = ScanPreset.CUSTOM) }
                }
                NumSlider("Trễ trước khi nhấn (ms)", c.delay.toFloat(), 0f..3000f) {
                    updateCfg { cur -> cur.copy(delay = it.roundToInt().toLong(), preset = ScanPreset.CUSTOM) }
                }
                NumSlider("Giãn cách giữa 2 lần nhấn / từ khóa (ms)", c.cooldown.toFloat(), 0f..10000f) {
                    updateCfg { cur -> cur.copy(cooldown = it.roundToInt().toLong(), preset = ScanPreset.CUSTOM) }
                }
                NumSlider("Số lần nhấn tối đa / từ khóa", c.max.toFloat(), 1f..50f) {
                    updateCfg { cur -> cur.copy(max = it.roundToInt()) }
                }
                NumSlider("Biên từ chối trùng lặp (%)", c.ambiguityMargin * 100f, 1f..20f) {
                    updateCfg { cur -> cur.copy(ambiguityMargin = it / 100f) }
                }

                ToggleRow("Không phân biệt hoa / thường", c.ignoreCase) {
                    updateCfg { cur -> cur.copy(ignoreCase = it) }
                }
                ToggleRow("Bỏ qua dấu câu", c.ignorePunct) {
                    updateCfg { cur -> cur.copy(ignorePunct = it) }
                }
                ToggleRow("Từ chối khi nhiều vị trí giống nhau", c.rejectAmbiguous) {
                    updateCfg { cur -> cur.copy(rejectAmbiguous = it) }
                }
                ToggleRow("Chống nhấn lặp cùng vị trí", c.preventRepeat) {
                    updateCfg { cur -> cur.copy(preventRepeat = it) }
                }
                ToggleRow("Dừng sau khi nhấn thành công", c.pauseAfter) {
                    updateCfg { cur -> cur.copy(pauseAfter = it) }
                }
            }

            // Click History
            item {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Lịch sử (${history.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (history.isNotEmpty()) {
                        TextButton(onClick = { Live.clearHistory() }) { Text("Xóa log") }
                    }
                }
            }

            if (history.isEmpty()) {
                item {
                    Text(
                        "Chưa có thao tác nào.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                items(history) { entry ->
                    Text(entry, style = MaterialTheme.typography.bodySmall)
                }
            }

            // OCR Preview
            item {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Text(
                    "Văn bản OCR nhận diện (${ocr.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }

            if (ocr.isEmpty()) {
                item {
                    Text(
                        "Chưa có dữ liệu OCR. Chuyển sang ứng dụng khác sau khi bấm BẮT ĐẦU.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                items(ocr) { item ->
                    val isMatched = item.matchedTarget != null
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = if (isMatched) ActiveGreenBg else MaterialTheme.colorScheme.surface
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(8.dp)) {
                            Text(
                                text = item.text,
                                fontWeight = if (isMatched) FontWeight.Bold else FontWeight.Normal,
                                color = if (isMatched) ActiveGreen else MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = buildString {
                                    append("Tọa độ: (${item.x}, ${item.y})")
                                    if (item.confidence > 0f) {
                                        append("  •  Tin cậy: ${(item.confidence * 100).roundToInt()}%")
                                    }
                                    if (!item.regionName.isNullOrBlank()) {
                                        append("  •  Vùng: ${item.regionName}")
                                    }
                                    if (item.matchedTarget != null) {
                                        append("  •  Khớp: \"${item.matchedTarget}\"")
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun MetricsCard(metrics: PipelineMetrics, running: Boolean) {
        fun fmt(ms: Double): String = String.format(Locale.US, "%.1f ms", ms)

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = if (running) "Hiệu năng thời gian thực" else "Thống kê phiên gần nhất",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = OnPurpleContainer
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "OCR gần nhất: ${if (metrics.ocr.hasData) fmt(metrics.ocr.lastMs) else "—"}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        "TB OCR: ${if (metrics.ocr.hasData) fmt(metrics.ocr.avgMs) else "—"}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "OCR min/max: ${if (metrics.ocr.hasData) "${fmt(metrics.ocr.minMs)} / ${fmt(metrics.ocr.maxMs)}" else "—"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "TB nhấn: ${if (metrics.click.hasData) fmt(metrics.click.avgMs) else "—"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "Nhận diện→Nhấn (TB): ${if (metrics.total.hasData) fmt(metrics.total.avgMs) else "—"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Chậm nhất: ${metrics.slowestStage?.label ?: "—"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = PurplePrimary
                    )
                }
                Text(
                    "Chụp: ${if (metrics.capture.hasData) fmt(metrics.capture.avgMs) else "—"}  •  " +
                        "Chuẩn bị: ${if (metrics.prep.hasData) fmt(metrics.prep.avgMs) else "—"}  •  " +
                        "Khớp: ${if (metrics.match.hasData) fmt(metrics.match.avgMs) else "—"}  •  " +
                        "Kiểm tra: ${if (metrics.validate.hasData) fmt(metrics.validate.avgMs) else "—"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
                Text(
                    "Nhấn thành công: ${metrics.successfulClicks}  •  Từ chối: ${metrics.rejectedMatches}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    "Khung hình — Nhận: ${metrics.framesReceived}  •  Xử lý: ${metrics.framesProcessed}  •  " +
                        "Bỏ qua (không đổi): ${metrics.framesSkippedUnchanged}  •  Rơi (cũ): ${metrics.framesDroppedStale}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "Lưu ý: Chu kỳ quét là lịch hẹn; số liệu trên là thời gian xử lý thực đo.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    @Composable
    private fun NumSlider(
        label: String,
        value: Float,
        range: ClosedFloatingPointRange<Float>,
        onChange: (Float) -> Unit
    ) {
        Text("$label: ${value.roundToInt()}", style = MaterialTheme.typography.bodyMedium)
        Slider(value = value.coerceIn(range.start, range.endInclusive), onValueChange = onChange, valueRange = range)
    }

    @Composable
    private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Switch(checked = checked, onCheckedChange = onChange)
        }
    }
}
