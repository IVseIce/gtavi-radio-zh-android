package com.gtaviradio.subtitles.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gtaviradio.subtitles.data.ImportProgress
import com.gtaviradio.subtitles.data.LanguageMode
import com.gtaviradio.subtitles.data.MicPolicyOption
import com.gtaviradio.subtitles.data.ResourcePackInfo
import com.gtaviradio.subtitles.data.SensitivityLevel
import com.gtaviradio.subtitles.data.SubtitleSettings
import kotlin.math.roundToInt

private val PRESET_COLORS = listOf(
    0xFFFFFFFFL, // Pure White
    0xFFFFE082L, // Warm Yellow
    0xFF80DEEAL, // Cyan
    0xFFA5D6A7L, // Mint
    0xFFFF80ABL  // Vice Pink
)

sealed interface PoliceImportState {
    data object Idle : PoliceImportState
    data class Importing(val progress: ImportProgress) : PoliceImportState
    data class Error(val message: String) : PoliceImportState
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsSheet(
    settings: SubtitleSettings,
    packs: List<ResourcePackInfo>,
    policeImportState: PoliceImportState,
    hardwareBadge: String = "",
    onImportPoliceZip: () -> Unit,
    onRemovePolicePack: () -> Unit,
    onOpenDebugPanel: () -> Unit,
    onOpenLanOutput: () -> Unit,
    onUpdate: ((SubtitleSettings) -> SubtitleSettings) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color(0xFF141821),
        contentColor = Color.White
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 8.dp)
        ) {
            Text(
                text = "字幕与识别设置",
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )
            Spacer(Modifier.height(14.dp))

            OutlinedButton(onClick = onOpenLanOutput) {
                Text(if (settings.lanSubtitleAddress == null) "局域网字幕输出" else "局域网字幕输出（已开启）")
            }
            Spacer(Modifier.height(12.dp))

            // Language mode
            SectionLabel("显示语言")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LanguageMode.entries.forEach { mode ->
                    FilterChip(
                        selected = settings.languageMode == mode,
                        onClick = { onUpdate { it.copy(languageMode = mode) } },
                        label = { Text(mode.label) }
                    )
                }
            }
            Spacer(Modifier.height(12.dp))

            // Font size
            SliderRow(
                label = "字体大小",
                valueText = "${settings.fontSizeSp.roundToInt()} sp",
                value = settings.fontSizeSp,
                range = 16f..52f,
                onChange = { v -> onUpdate { it.copy(fontSizeSp = v) } }
            )

            // Text color
            SectionLabel("文字颜色")
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PRESET_COLORS.forEach { argb ->
                    val selected = settings.textColorArgb == argb
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(Color(argb))
                            .border(
                                width = if (selected) 3.dp else 1.dp,
                                color = if (selected) Color(0xFFFF4D8D) else Color.White.copy(alpha = 0.3f),
                                shape = CircleShape
                            )
                            .clickable { onUpdate { it.copy(textColorArgb = argb) } }
                    )
                }
            }
            Spacer(Modifier.height(12.dp))

            // Background opacity
            SliderRow(
                label = "背景透明度",
                valueText = "${(settings.bgOpacity * 100).roundToInt()}%",
                value = settings.bgOpacity,
                range = 0f..0.95f,
                onChange = { v -> onUpdate { it.copy(bgOpacity = v) } }
            )

            // Vertical position
            SliderRow(
                label = "垂直位置 (上 → 下)",
                valueText = "${(settings.verticalPosition * 100).roundToInt()}%",
                value = settings.verticalPosition,
                range = 0.15f..0.92f,
                onChange = { v -> onUpdate { it.copy(verticalPosition = v) } }
            )

            // Horizontal margin
            SliderRow(
                label = "左右边距",
                valueText = "${settings.horizontalMarginDp.roundToInt()} dp",
                value = settings.horizontalMarginDp,
                range = 16f..140f,
                onChange = { v -> onUpdate { it.copy(horizontalMarginDp = v) } }
            )

            // Sync offset
            SliderRow(
                label = "时间轴微调偏移",
                valueText = "${settings.syncOffsetMs} ms",
                value = settings.syncOffsetMs.toFloat(),
                range = -2000f..2000f,
                onChange = { v -> onUpdate { it.copy(syncOffsetMs = (v / 50f).roundToInt() * 50) } }
            )

            // Sensitivity & Multi-mic Policy
            SectionLabel("识别引擎灵敏度（抗外放抢救）")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SensitivityLevel.entries.forEach { lvl ->
                    val lbl = if (lvl == SensitivityLevel.EXTREME) "${lvl.label}(推荐)" else lvl.label
                    FilterChip(
                        selected = settings.sensitivityLevel == lvl,
                        onClick = { onUpdate { it.copy(sensitivityLevel = lvl) } },
                        label = { Text(lbl, fontSize = 12.sp) }
                    )
                }
            }
            Spacer(Modifier.height(10.dp))

            val micLabel = if (hardwareBadge.isNotBlank()) "多麦克风阵列策略（当前: $hardwareBadge）" else "多麦克风阵列策略"
            SectionLabel(micLabel)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                MicPolicyOption.entries.forEach { pol ->
                    FilterChip(
                        selected = settings.micPolicy == pol,
                        onClick = { onUpdate { it.copy(micPolicy = pol) } },
                        label = { Text(pol.label, fontSize = 12.sp) }
                    )
                }
            }
            Spacer(Modifier.height(10.dp))

            // Silence threshold & mic gain
            SliderRow(
                label = "静音门限 (外放抗噪)",
                valueText = "${settings.silenceDb.roundToInt()} dBFS",
                value = settings.silenceDb,
                range = -85f..-35f,
                onChange = { v -> onUpdate { it.copy(silenceDb = v) } }
            )

            SliderRow(
                label = "麦克风增益",
                valueText = "${String.format("%.1f", settings.micGain)}x",
                value = settings.micGain,
                range = 0.5f..8.0f,
                onChange = { v -> onUpdate { it.copy(micGain = v) } }
            )

            // Toggles
            ToggleRow(
                label = "文字描边阴影",
                checked = settings.strokeEnabled,
                onCheckedChange = { c -> onUpdate { it.copy(strokeEnabled = c) } }
            )
            ToggleRow(
                label = "显示顶部电台状态栏",
                checked = settings.showStatusPill,
                onCheckedChange = { c -> onUpdate { it.copy(showStatusPill = c) } }
            )

            if (packs.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                SectionLabel("同时启用的字幕资源库")
                packs.forEach { pack ->
                    val checked = when (pack.id) {
                        "radio" -> settings.enableRadio
                        "music" -> settings.enableMusic
                        "npc" -> settings.enableNpc
                        "police" -> settings.enablePolice
                        else -> false
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (checked) Color(0xFFFF4D8D).copy(alpha = 0.16f) else Color.White.copy(alpha = 0.06f))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(pack.name, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            Text("${pack.tracks} 音轨 · ${pack.cues} 条字幕", color = Color.White.copy(alpha = 0.6f), fontSize = 12.sp)
                        }
                        Switch(
                            checked = checked,
                            onCheckedChange = { c ->
                                when (pack.id) {
                                    "radio" -> onUpdate { it.copy(enableRadio = c) }
                                    "music" -> onUpdate { it.copy(enableMusic = c) }
                                    "npc" -> onUpdate { it.copy(enableNpc = c) }
                                    "police" -> onUpdate { it.copy(enablePolice = c) }
                                }
                            }
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            SectionLabel("外部扩展包 · 警用电台 (Police)")
            val policeInstalled = packs.any { it.id == "police" }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White.copy(alpha = 0.06f))
                    .padding(12.dp)
            ) {
                when (policeImportState) {
                    is PoliceImportState.Importing -> {
                        val p = policeImportState.progress
                        val ratio = if (p.totalBytes > 0) (p.bytesWritten.toFloat() / p.totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
                        val doneMb = p.bytesWritten / (1024 * 1024)
                        val totalMb = p.totalBytes / (1024 * 1024)
                        Text("正在导入警用电台扩展包...", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(progress = { ratio }, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(4.dp))
                        Text("${p.currentFile} · $doneMb / $totalMb MB", color = Color.White.copy(alpha = 0.65f), fontSize = 12.sp)
                    }
                    is PoliceImportState.Error -> {
                        Text("导入失败: ${policeImportState.message}", color = Color(0xFFFF8A80), fontSize = 13.sp)
                        Spacer(Modifier.height(8.dp))
                        Button(
                            onClick = onImportPoliceZip,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF4D8D))
                        ) {
                            Text("重新选择 police_pack.zip")
                        }
                    }
                    PoliceImportState.Idle -> {
                        if (policeInstalled) {
                            Text("已导入警用电台扩展包 (~2.1 GB)，可在上方开关中随时启用或关闭。", color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp)
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = onImportPoliceZip) {
                                    Text("重新导入 .zip", color = Color.White)
                                }
                                OutlinedButton(onClick = onRemovePolicePack) {
                                    Text("卸载释放空间", color = Color(0xFFFF8A80))
                                }
                            }
                        } else {
                            Text(
                                "警用电台库约 2.1 GB（未打包进 APK）。将 PC 工具生成的 police_pack.zip 拷贝到手机后点击导入：",
                                color = Color.White.copy(alpha = 0.72f),
                                fontSize = 12.sp
                            )
                            Spacer(Modifier.height(8.dp))
                            Button(
                                onClick = onImportPoliceZip,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF4D8D))
                            ) {
                                Text("选择 police_pack.zip 导入")
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            OutlinedButton(
                onClick = onOpenDebugPanel,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("打开开发者调试面板（状态 · 麦克风 · 参数 · 日志）", color = Color(0xFF38BDF8))
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        color = Color.White.copy(alpha = 0.7f),
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(bottom = 6.dp)
    )
}

@Composable
private fun SliderRow(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp)
            Text(valueText, color = Color(0xFFFF85B3), fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range
        )
    }
}

@Composable
private fun ToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = Color.White.copy(alpha = 0.88f), fontSize = 14.sp)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
