package com.gtaviradio.subtitles.audio

import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class DebugLogLevel {
    INFO, MIC, LOCKED, WARN, ERROR
}

data class DebugLogEntry(
    val timestamp: String,
    val level: DebugLogLevel,
    val tag: String,
    val message: String
)

data class DebugSnapshot(
    // Device & Capture Hardware
    val deviceSummary: String = "${Build.BRAND} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})",
    val abiSummary: String = Build.SUPPORTED_ABIS.joinToString(", "),
    val unprocessedSupported: String = "检测中",
    val activeTierLabel: String = "未启动",
    val captureFormatLabel: String = "-",
    val clientSilenced: Boolean = false,
    val inputDevicesSummary: String = "-",
    val activeMicsSummary: String = "-",
    val cachedProfileKey: String = "-",
    val blacklistedTiers: List<String> = emptyList(),

    // DSP & Engine Live Telemetry
    val sensitivityLabel: String = "极限高敏",
    val micPolicyLabel: String = "自动全兼容多麦阵列",
    val silenceDb: Float = -70f,
    val micGain: Float = 2.5f,
    val syncOffsetMs: Int = 0,
    val loadedPacksSummary: String = "-",
    val workerThreads: Int = 0,
    val throttleLevel: Int = 0,
    val stepEmaMs: Double = 0.0,
    val lastStepMs: Double = 0.0,
    val physicalChannels: Int = 1,
    val effectiveChannels: Int = 1,
    val fakeStereo: Boolean = false,
    val tauSamples: Double = 0.0,
    val tauMs: Double = 0.0,
    val coherence: Double = 0.0,
    val rawLevelDb: Double = -100.0,
    val voiceSnrDb: Double = 0.0,
    val activeDomain: String = "BG",
    val engineStateLabel: String = "INITIALIZING",
    val hitViewName: String = "-",
    val matchStageName: String = "-",
    val activeTrackSummary: String = "-",
    val ctxSummary: String = "未激活",
    val nativeMetricsRaw: String = "",

    // Rolling Logs (~250)
    val logs: List<DebugLogEntry> = emptyList()
)

object DebugDiagnostics {
    private const val MAX_LOGS = 250
    private val lock = Any()
    private val logBuffer = ArrayDeque<DebugLogEntry>(MAX_LOGS + 8)
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val _snapshot = MutableStateFlow(DebugSnapshot())
    val snapshot: StateFlow<DebugSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var current = DebugSnapshot()

    fun log(level: DebugLogLevel, tag: String, message: String) {
        when (level) {
            DebugLogLevel.ERROR -> Log.e(tag, message)
            DebugLogLevel.WARN -> Log.w(tag, message)
            else -> Log.i(tag, message)
        }
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val entry = DebugLogEntry(ts, level, tag, message)
        synchronized(lock) {
            while (logBuffer.size >= MAX_LOGS) {
                logBuffer.removeFirst()
            }
            logBuffer.addLast(entry)
            current = current.copy(logs = logBuffer.toList())
            _snapshot.value = current
        }
    }

    fun updateHardware(
        unprocessedSupported: String? = null,
        activeTierLabel: String? = null,
        captureFormatLabel: String? = null,
        clientSilenced: Boolean? = null,
        inputDevicesSummary: String? = null,
        activeMicsSummary: String? = null,
        cachedProfileKey: String? = null,
        blacklistedTiers: List<String>? = null
    ) {
        synchronized(lock) {
            current = current.copy(
                unprocessedSupported = unprocessedSupported ?: current.unprocessedSupported,
                activeTierLabel = activeTierLabel ?: current.activeTierLabel,
                captureFormatLabel = captureFormatLabel ?: current.captureFormatLabel,
                clientSilenced = clientSilenced ?: current.clientSilenced,
                inputDevicesSummary = inputDevicesSummary ?: current.inputDevicesSummary,
                activeMicsSummary = activeMicsSummary ?: current.activeMicsSummary,
                cachedProfileKey = cachedProfileKey ?: current.cachedProfileKey,
                blacklistedTiers = blacklistedTiers ?: current.blacklistedTiers
            )
            _snapshot.value = current
        }
    }

    fun updateEngine(
        sensitivityLabel: String,
        micPolicyLabel: String,
        silenceDb: Float,
        micGain: Float,
        syncOffsetMs: Int,
        loadedPacksSummary: String,
        workerThreads: Int,
        throttleLevel: Int,
        stepEmaMs: Double,
        lastStepMs: Double,
        physicalChannels: Int,
        effectiveChannels: Int,
        fakeStereo: Boolean,
        tauSamples: Double,
        tauMs: Double,
        coherence: Double,
        rawLevelDb: Double,
        voiceSnrDb: Double,
        activeDomain: String,
        engineStateLabel: String,
        hitViewName: String,
        matchStageName: String,
        activeTrackSummary: String,
        ctxSummary: String,
        nativeReportRaw: String
    ) {
        // Parse any native ring log lines embedded after ---LOG_START---
        val split = nativeReportRaw.split("---LOG_START---\n", limit = 2)
        val headerSection = split.getOrNull(0)?.trim() ?: ""
        val logSection = split.getOrNull(1)

        synchronized(lock) {
            if (!logSection.isNullOrBlank()) {
                val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
                for (rawLine in logSection.lineSequence()) {
                    val line = rawLine.trim()
                    if (line.isEmpty()) continue
                    val lvl = when {
                        line.startsWith("ERR") -> DebugLogLevel.ERROR
                        line.startsWith("WARN") -> DebugLogLevel.WARN
                        line.startsWith("LOCKED") -> DebugLogLevel.LOCKED
                        line.startsWith("MIC") -> DebugLogLevel.MIC
                        else -> DebugLogLevel.INFO
                    }
                    while (logBuffer.size >= MAX_LOGS) logBuffer.removeFirst()
                    logBuffer.addLast(DebugLogEntry(ts, lvl, "Native", line))
                }
            }
            current = current.copy(
                sensitivityLabel = sensitivityLabel,
                micPolicyLabel = micPolicyLabel,
                silenceDb = silenceDb,
                micGain = micGain,
                syncOffsetMs = syncOffsetMs,
                loadedPacksSummary = loadedPacksSummary,
                workerThreads = workerThreads,
                throttleLevel = throttleLevel,
                stepEmaMs = stepEmaMs,
                lastStepMs = lastStepMs,
                physicalChannels = physicalChannels,
                effectiveChannels = effectiveChannels,
                fakeStereo = fakeStereo,
                tauSamples = tauSamples,
                tauMs = tauMs,
                coherence = coherence,
                rawLevelDb = rawLevelDb,
                voiceSnrDb = voiceSnrDb,
                activeDomain = activeDomain,
                engineStateLabel = engineStateLabel,
                hitViewName = hitViewName,
                matchStageName = matchStageName,
                activeTrackSummary = activeTrackSummary,
                ctxSummary = ctxSummary,
                nativeMetricsRaw = headerSection,
                logs = logBuffer.toList()
            )
            _snapshot.value = current
        }
    }

    fun formatFullClipboardReport(): String {
        val s = current
        return buildString {
            appendLine("=== GTA VI 实时字幕 诊断报告 ===")
            appendLine("设备: ${s.deviceSummary}")
            appendLine("ABI: ${s.abiSummary}")
            appendLine("UNPROCESSED 支持: ${s.unprocessedSupported}")
            appendLine("采集档案: ${s.activeTierLabel} (${s.captureFormatLabel})")
            appendLine("被系统静音抢占(isClientSilenced): ${s.clientSilenced}")
            appendLine("缓存签名: ${s.cachedProfileKey}")
            appendLine("已触发拉黑/降级阶梯: ${if (s.blacklistedTiers.isEmpty()) "无" else s.blacklistedTiers.joinToString()}")
            appendLine("--- 输入设备列表 ---")
            appendLine(s.inputDevicesSummary)
            appendLine("--- 物理激活麦克风 ---")
            appendLine(s.activeMicsSummary)
            appendLine("--- 多麦与算法遥测 ---")
            appendLine("灵敏度=${s.sensitivityLabel} | 麦策略=${s.micPolicyLabel} | 门限=${s.silenceDb}dBFS | 增益=${s.micGain}x | 偏移=${s.syncOffsetMs}ms")
            appendLine("资源库: ${s.loadedPacksSummary}")
            appendLine("通道: phys=${s.physicalChannels} eff=${s.effectiveChannels} fakeStereo=${s.fakeStereo} | tau=${String.format(Locale.US, "%.2f", s.tauSamples)}smp (${String.format(Locale.US, "%.2f", s.tauMs)}ms) coh=${String.format(Locale.US, "%.2f", s.coherence)}")
            appendLine("音频电平: ${String.format(Locale.US, "%.1f", s.rawLevelDb)}dBFS | 语音SNR: ${String.format(Locale.US, "%.1f", s.voiceSnrDb)}dB")
            appendLine("调度器: threads=${s.workerThreads} throttle=L${s.throttleLevel} ema=${String.format(Locale.US, "%.1f", s.stepEmaMs)}ms last=${String.format(Locale.US, "%.1f", s.lastStepMs)}ms")
            appendLine("跟踪状态: [${s.activeDomain}] ${s.engineStateLabel} | 视图=${s.hitViewName} | 算法=${s.matchStageName} | ${s.activeTrackSummary}")
            appendLine("NPC上下文: ${s.ctxSummary}")
            if (s.nativeMetricsRaw.isNotBlank()) {
                appendLine("--- C++ 原生统计 ---")
                appendLine(s.nativeMetricsRaw)
            }
            appendLine("--- 运行日志 (最新 ${s.logs.size} 条) ---")
            for (e in s.logs) {
                appendLine("${e.timestamp} [${e.level.name}/${e.tag}] ${e.message}")
            }
        }
    }
}
