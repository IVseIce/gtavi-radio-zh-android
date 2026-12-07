package com.gtaviradio.subtitles.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.gtaviradio.subtitles.audio.DebugDiagnostics
import com.gtaviradio.subtitles.audio.DebugLogLevel
import java.util.Locale

@Composable
fun DebugPanelDialog(
    onResetProbeCache: () -> Unit,
    onDismiss: () -> Unit
) {
    val snap by DebugDiagnostics.snapshot.collectAsState()
    val context = LocalContext.current
    var pauseScroll by remember { mutableStateOf(false) }
    val logListState = rememberLazyListState()

    LaunchedEffect(snap.logs.size, pauseScroll) {
        if (!pauseScroll && snap.logs.isNotEmpty()) {
            logListState.scrollToItem(snap.logs.lastIndex)
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF0E1118))
                .border(1.dp, Color(0xFF2D3548), RoundedCornerShape(16.dp))
                .padding(14.dp)
        ) {
            // Top bar with action controls + One-Click Copy
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "开发者调试面板 · 硬件 / 麦克风阵列 / 引擎遥测 / 实时日志",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(onClick = { pauseScroll = !pauseScroll }) {
                        Text(if (pauseScroll) "恢复滚动" else "暂停滚动", color = Color.White, fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = {
                        onResetProbeCache()
                        Toast.makeText(context, "已清空探测黑名单并触发重新适配", Toast.LENGTH_SHORT).show()
                    }) {
                        Icon(Icons.Default.Refresh, contentDescription = null, tint = Color(0xFFFBBF24))
                        Spacer(Modifier.width(4.dp))
                        Text("重置探测缓存", color = Color(0xFFFBBF24), fontSize = 12.sp)
                    }
                    Button(
                        onClick = {
                            val report = DebugDiagnostics.formatFullClipboardReport()
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("GTAVI Subtitle Debug Report", report))
                            Toast.makeText(context, "已一键复制完整调试信息到剪贴板", Toast.LENGTH_SHORT).show()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981))
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, tint = Color.Black)
                        Spacer(Modifier.width(4.dp))
                        Text("一键复制", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "关闭", tint = Color.White)
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Landscape two-column body: Left=Status&Params, Right=Live Logs
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(
                    modifier = Modifier
                        .weight(0.52f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    DebugSectionCard(title = "1. 设备与多麦克风硬件状态") {
                        DebugKV("机型系统", snap.deviceSummary)
                        DebugKV("架构 ABI", snap.abiSummary)
                        DebugKV("UNPROCESSED", snap.unprocessedSupported)
                        DebugKV("当前阶梯", snap.activeTierLabel, highlight = Color(0xFF34D399))
                        DebugKV("采集参数", snap.captureFormatLabel)
                        DebugKV(
                            "静音抢占",
                            if (snap.clientSilenced) "TRUE (被系统助手/通话抢占)" else "FALSE (正常独占/采集)",
                            highlight = if (snap.clientSilenced) Color(0xFFF87171) else Color(0xFF9CA3AF)
                        )
                        DebugKV(
                            "通道拓扑",
                            "物理 ${snap.physicalChannels}ch -> 有效独立 ${snap.effectiveChannels}ch" +
                                if (snap.fakeStereo) " (已自动折叠伪立体声)" else ""
                        )
                        DebugKV(
                            "GCC-PHAT",
                            "时延 tau = ${String.format(Locale.US, "%.2f", snap.tauSamples)} smp (${
                                String.format(Locale.US, "%.2f", snap.tauMs)
                            } ms) · 相干度 = ${String.format(Locale.US, "%.2f", snap.coherence)}"
                        )
                        DebugKV(
                            "拉黑档案",
                            if (snap.blacklistedTiers.isEmpty()) "无" else snap.blacklistedTiers.joinToString(", "),
                            highlight = if (snap.blacklistedTiers.isEmpty()) Color(0xFF9CA3AF) else Color(0xFFFBBF24)
                        )
                        DebugKV("激活物理麦", snap.activeMicsSummary)
                        DebugKV("输入设备树", snap.inputDevicesSummary)
                    }

                    DebugSectionCard(title = "2. 算法参数 · 调度器 · 双域状态") {
                        DebugKV("灵敏度档位", snap.sensitivityLabel)
                        DebugKV("多麦策略", snap.micPolicyLabel)
                        DebugKV("静音/增益/偏移", "${snap.silenceDb.toInt()} dBFS / ${snap.micGain}x / ${snap.syncOffsetMs} ms")
                        DebugKV(
                            "电平与SNR",
                            "尾窗 ${String.format(Locale.US, "%.1f", snap.rawLevelDb)} dBFS · 语音频带SNR ${
                                String.format(Locale.US, "%.1f", snap.voiceSnrDb)
                            } dB"
                        )
                        DebugKV(
                            "算力调度",
                            "原生线程 ${snap.workerThreads} 核 · 节流 L${snap.throttleLevel} · EMA ${
                                String.format(Locale.US, "%.1f", snap.stepEmaMs)
                            }ms / 末步 ${String.format(Locale.US, "%.1f", snap.lastStepMs)}ms"
                        )
                        DebugKV("输出状态", "[${snap.activeDomain}] ${snap.engineStateLabel} · ${snap.activeTrackSummary}")
                        DebugKV("命中路径", "声学视图=${snap.hitViewName} · 算法Stage=${snap.matchStageName}")
                        DebugKV("NPC 上下文", snap.ctxSummary)
                        DebugKV("已挂资源库", snap.loadedPacksSummary)
                        if (snap.nativeMetricsRaw.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = snap.nativeMetricsRaw,
                                color = Color(0xFFA5B4FC),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                lineHeight = 14.sp
                            )
                        }
                    }
                }

                // Right Column: Rolling Monospaced Log
                Column(
                    modifier = Modifier
                        .weight(0.48f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF07090D))
                        .border(1.dp, Color(0xFF232938), RoundedCornerShape(10.dp))
                        .padding(10.dp)
                ) {
                    Text(
                        text = "3. 实时诊断日志 (${snap.logs.size}/250 条)",
                        color = Color(0xFFFF85B3),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(6.dp))
                    LazyColumn(
                        state = logListState,
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        items(snap.logs) { entry ->
                            val color = when (entry.level) {
                                DebugLogLevel.LOCKED -> Color(0xFF34D399)
                                DebugLogLevel.MIC -> Color(0xFF38BDF8)
                                DebugLogLevel.WARN -> Color(0xFFFBBF24)
                                DebugLogLevel.ERROR -> Color(0xFFF87171)
                                DebugLogLevel.INFO -> Color(0xFFD1D5DB)
                            }
                            Text(
                                text = "${entry.timestamp} [${entry.tag}] ${entry.message}",
                                color = color,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                lineHeight = 14.sp
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DebugSectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF151923))
            .border(1.dp, Color(0xFF252C3D), RoundedCornerShape(10.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = title,
            color = Color(0xFFFF85B3),
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold
        )
        content()
    }
}

@Composable
private fun DebugKV(
    key: String,
    value: String,
    highlight: Color = Color(0xFFE5E7EB)
) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "$key: ",
            color = Color(0xFF9CA3AF),
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace
        )
        Text(
            text = value,
            color = highlight,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            lineHeight = 14.sp
        )
    }
}
