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
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    DashboardScreen()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Live.accessibilityOn.value = ClickService.instance != null
    }

    @Composable
    private fun DashboardScreen() {
        var cfg by remember { mutableStateOf<Config?>(null) }
        LaunchedEffect(Unit) { cfg = loadConfig() }
        val c = cfg ?: return

        // Debounce DataStore writes while dragging sliders
        LaunchedEffect(c) {
            delay(250)
            save(c)
        }

        val running by Live.running.collectAsState()
        val accessibilityOn by Live.accessibilityOn.collectAsState()
        val ocr by Live.ocr.collectAsState()
        val history by Live.history.collectAsState()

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
                    fontWeight = FontWeight.Bold
                )
            }

            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (running) Color(0xFFE6F4EA) else MaterialTheme.colorScheme.surfaceVariant
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = if (running) "● Đang quét màn hình" else "○ Đã dừng",
                            style = MaterialTheme.typography.titleMedium,
                            color = if (running) Color(0xFF137333) else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Trợ năng: ${if (accessibilityOn) "Đã bật" else "Chưa bật"}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (accessibilityOn) Color(0xFF137333) else Color(0xFFB3261E)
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
                                    ButtonDefaults.buttonColors(containerColor = Color(0xFFD93025))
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
                            text = "Lưu ý: Khi thay đổi cấu hình, hãy dừng và bấm BẮT ĐẦU lại để áp dụng.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            item {
                Text("Từ khóa mục tiêu", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }

            itemsIndexed(c.targets) { i, t ->
                fun updateTarget(updated: Target) {
                    cfg = c.copy(targets = c.targets.toMutableList().also { it[i] = updated })
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Checkbox(checked = t.on, onCheckedChange = { updateTarget(t.copy(on = it)) })
                    OutlinedTextField(
                        value = t.text,
                        onValueChange = { updateTarget(t.copy(text = it)) },
                        placeholder = { Text("Ví dụ: Đăng nhập, Tiếp tục...") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(4.dp))
                    TextButton(
                        onClick = { cfg = c.copy(targets = c.targets.filterIndexed { j, _ -> j != i }) }
                    ) {
                        Text("Xóa")
                    }
                }
            }

            item {
                OutlinedButton(
                    onClick = { cfg = c.copy(targets = c.targets + Target("")) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("+ Thêm từ khóa")
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Text("Chế độ khớp", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Mode.entries.forEach { m ->
                        FilterChip(
                            selected = c.mode == m,
                            onClick = { cfg = c.copy(mode = m) },
                            label = { Text(m.name) }
                        )
                    }
                }
                NumSlider("Ngưỡng tương đồng (%)", c.threshold * 100, 70f..100f) {
                    cfg = c.copy(threshold = it / 100f)
                }
                NumSlider("Chu kỳ quét (ms)", c.interval.toFloat(), 300f..5000f) {
                    cfg = c.copy(interval = it.toLong())
                }
                NumSlider("Trễ trước khi nhấn (ms)", c.delay.toFloat(), 0f..3000f) {
                    cfg = c.copy(delay = it.toLong())
                }
                NumSlider("Giãn cách giữa 2 lần nhấn (ms)", c.cooldown.toFloat(), 500f..30000f) {
                    cfg = c.copy(cooldown = it.toLong())
                }
                NumSlider("Số lần nhấn tối đa / từ khóa", c.max.toFloat(), 1f..50f) {
                    cfg = c.copy(max = it.toInt())
                }
                ToggleRow("Không phân biệt hoa / thường", c.ignoreCase) { cfg = c.copy(ignoreCase = it) }
                ToggleRow("Bỏ qua dấu câu", c.ignorePunct) { cfg = c.copy(ignorePunct = it) }
                ToggleRow("Chống nhấn lặp cùng vị trí", c.preventRepeat) { cfg = c.copy(preventRepeat = it) }
                ToggleRow("Dừng sau khi nhấn thành công", c.pauseAfter) { cfg = c.copy(pauseAfter = it) }
            }

            item {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Lịch sử (${history.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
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
                            containerColor = if (isMatched) Color(0xFFE6F4EA) else MaterialTheme.colorScheme.surface
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(8.dp)) {
                            Text(
                                text = item.text,
                                fontWeight = if (isMatched) FontWeight.Bold else FontWeight.Normal,
                                color = if (isMatched) Color(0xFF137333) else MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = buildString {
                                    append("Tọa độ: (${item.x}, ${item.y})")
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
    private fun NumSlider(
        label: String,
        value: Float,
        range: ClosedFloatingPointRange<Float>,
        onChange: (Float) -> Unit
    ) {
        Text("$label: ${value.toInt()}", style = MaterialTheme.typography.bodyMedium)
        Slider(value = value, onValueChange = onChange, valueRange = range)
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
