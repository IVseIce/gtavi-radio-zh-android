package com.gtaviradio.subtitles.audio

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.MicrophoneDirection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.gtaviradio.subtitles.data.MicPolicyOption
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class CaptureTier(
    val id: String,
    val tierNum: Int,
    val description: String,
    val source: Int,
    val sampleRate: Int,
    val encoding: Int,
    val channels: Int,
    val channelMask: Int,
    val isIndexMask: Boolean,
    val preferredDeviceId: Int? = null,
    val preferredDirection: Int? = null,
    val experimental: Boolean = true
) {
    val isFloat: Boolean get() = encoding == AudioFormat.ENCODING_PCM_FLOAT
    val encodingLabel: String get() = if (isFloat) "PCM_FLOAT" else "PCM_16BIT"
    val sourceLabel: String
        get() = when (source) {
            MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
            MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER"
            MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
            MediaRecorder.AudioSource.MIC -> "MIC"
            else -> "SRC_$source"
        }
}

interface CaptureStreamListener {
    fun onStreamStarted(tier: CaptureTier)
    fun onPcm16Frames(samples: ShortArray, frames: Int)
    fun onFloatFrames(samples: FloatArray, frames: Int)
    fun onCaptureFatal(message: String)
}

/**
 * Adaptive cross-OEM multi-microphone capture engine (API 26–35+):
 *  - Probes AudioDeviceInfo, external USB/wired mics, @:both/@:back/@:bottom topology & UNPROCESSED property
 *  - Builds 8-tier fallback ladder respecting user MicPolicyOption
 *  - Pre-open crash sentinel + 1.2s read watchdog + 3-packet non-zero verification + isClientSilenced recovery
 *  - Automatically detects and blacklists toxic vendor HAL modes per-device with persistent caching
 *  - Live USB/wired headset hotplug switch via AudioDeviceCallback
 */
class AudioCaptureManager(private val context: Context) {

    companion object {
        private const val TAG = "GameSubCapture"
        private const val PREFS_NAME = "gamesub_capture_probe_v1"
        private const val KEY_PROBING_SIG = "probing_tier_sig"
        private const val KEY_BLACKLIST = "blacklisted_tiers_v1"
        private const val KEY_CACHED_PREFIX = "cached_tier_"
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val restartRequested = AtomicBoolean(false)
    private val running = AtomicBoolean(false)

    @Volatile private var currentPolicy = MicPolicyOption.AUTO_ADAPTIVE
    @Volatile private var currentRecorder: AudioRecord? = null
    @Volatile private var silencedByCallback = false

    private var deviceCallback: AudioDeviceCallback? = null
    private var recordingCallback: AudioManager.AudioRecordingCallback? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        recoverFromPriorCrashSentinel()
    }

    private fun recoverFromPriorCrashSentinel() {
        val crashedSig = prefs.getString(KEY_PROBING_SIG, null)
        if (!crashedSig.isNullOrBlank()) {
            addToBlacklist(crashedSig)
            prefs.edit().remove(KEY_PROBING_SIG).commit()
            DebugDiagnostics.log(
                DebugLogLevel.WARN, TAG,
                "检测到上次尝试 [$crashedSig] 时异常退出，已自动永久拉黑并降级绕过"
            )
            refreshBlacklistTelemetry()
        }
    }

    fun setPolicy(policy: MicPolicyOption) {
        if (currentPolicy != policy) {
            currentPolicy = policy
            restartRequested.set(true)
            DebugDiagnostics.log(DebugLogLevel.MIC, TAG, "切换多麦策略 -> ${policy.label}")
        }
    }

    fun clearProbeCacheAndRestart() {
        prefs.edit().clear().commit()
        silencedByCallback = false
        DebugDiagnostics.updateHardware(blacklistedTiers = emptyList(), cachedProfileKey = "已重置")
        DebugDiagnostics.log(DebugLogLevel.WARN, TAG, "已清空本机硬件探测缓存与黑名单，重新探测最优阶梯")
        restartRequested.set(true)
    }

    fun onForegroundResumed() {
        if (silencedByCallback) {
            silencedByCallback = false
            restartRequested.set(true)
        }
    }

    private fun blacklistSet(): MutableSet<String> {
        return prefs.getStringSet(KEY_BLACKLIST, emptySet())?.toMutableSet() ?: mutableSetOf()
    }

    private fun addToBlacklist(sig: String) {
        val set = blacklistSet()
        if (set.add(sig)) {
            prefs.edit().putStringSet(KEY_BLACKLIST, set).commit()
            refreshBlacklistTelemetry()
        }
    }

    private fun refreshBlacklistTelemetry() {
        DebugDiagnostics.updateHardware(blacklistedTiers = blacklistSet().sorted())
    }

    @SuppressLint("MissingPermission")
    fun inspectHardwareSummary(): Pair<String, Boolean> {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val unprocessedProp = runCatching {
            audioManager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        }.getOrDefault(false)

        val devSummary = buildString {
            for (d in inputs) {
                val typeName = deviceTypeLabel(d.type)
                val addr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) d.address else ""
                val rates = d.sampleRates.joinToString(",")
                val chs = d.channelCounts.joinToString(",")
                val idxMasks = d.channelIndexMasks.joinToString(",") { "0x${it.toString(16)}" }
                val posMasks = d.channelMasks.joinToString(",") { "0x${it.toString(16)}" }
                val encs = d.encodings.joinToString(",") {
                    when (it) {
                        AudioFormat.ENCODING_PCM_16BIT -> "16b"
                        AudioFormat.ENCODING_PCM_FLOAT -> "flt"
                        else -> "$it"
                    }
                }
                append("id=${d.id} $typeName")
                if (addr.isNotBlank()) append("($addr)")
                append(" sr=[$rates] ch=[$chs] enc=[$encs]")
                if (posMasks.isNotBlank()) append(" pos=[$posMasks]")
                if (idxMasks.isNotBlank()) append(" idx=[$idxMasks]")
                appendLine()
            }
        }.trim().ifEmpty { "无可用输入设备" }

        DebugDiagnostics.updateHardware(
            unprocessedSupported = if (unprocessedProp) "支持 (HAL Raw)" else "系统标称不支持(自动降级CAMCORDER/MIC)",
            inputDevicesSummary = devSummary,
            blacklistedTiers = blacklistSet().sorted()
        )
        return envSignature(inputs) to unprocessedProp
    }

    private fun envSignature(inputs: Array<AudioDeviceInfo>): String {
        val extSig = inputs.filter {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }.joinToString("+") { "${it.type}:${it.id}" }.ifEmpty { "builtin" }
        val sig = "${Build.BOARD}_${Build.VERSION.SDK_INT}_${extSig}_${currentPolicy.name}"
        DebugDiagnostics.updateHardware(cachedProfileKey = sig)
        return sig
    }

    private fun buildLadder(
        policy: MicPolicyOption,
        inputs: Array<AudioDeviceInfo>,
        unprocessedSupported: Boolean
    ): List<CaptureTier> {
        val ladder = ArrayList<CaptureTier>(24)

        val externalMic = inputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
        }
        val builtinMics = inputs.filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val maxAdvCh = builtinMics.flatMap { it.channelCounts.toList() }.maxOrNull() ?: 1
        val has4ChIdx = builtinMics.any { d -> d.channelIndexMasks.any { (it and 0xF) == 0xF } } || maxAdvCh >= 4
        val has3ChIdx = builtinMics.any { d -> d.channelIndexMasks.any { (it and 0x7) == 0x7 } } || maxAdvCh >= 3
        val bothBuiltin = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builtinMics.firstOrNull { it.address.contains("both", ignoreCase = true) }
        } else null
        val backBuiltin = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builtinMics.firstOrNull {
                it.address.contains("back", ignoreCase = true) || it.address.contains("top", ignoreCase = true)
            }
        } else null
        val bottomBuiltin = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builtinMics.firstOrNull { it.address.contains("bottom", ignoreCase = true) }
        } else null

        val hasFrontBackMask = builtinMics.any { d -> d.channelMasks.any { it == 0x30 } }
        val hasStereoMask = builtinMics.isEmpty() || builtinMics.any { d ->
            d.channelCounts.contains(2) || d.channelMasks.any { it == AudioFormat.CHANNEL_IN_STEREO }
        }
        val supportsFloat = builtinMics.any { d -> d.encodings.contains(AudioFormat.ENCODING_PCM_FLOAT) }

        val srcListRaw = if (unprocessedSupported) {
            listOf(
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.CAMCORDER,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
            )
        } else {
            listOf(
                MediaRecorder.AudioSource.CAMCORDER,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
            )
        }

        // 0. If external USB / wired headset mic is plugged in, probe it first!
        if (externalMic != null && policy != MicPolicyOption.SAFE_MONO) {
            val extChs = externalMic.channelCounts.filter { it in 1..2 }.sortedDescending().ifEmpty { listOf(1) }
            val extRates = externalMic.sampleRates.filter { it in 16000..48000 }.sortedDescending()
                .ifEmpty { listOf(48000, 44100) }
            for (ch in extChs) {
                val mask = if (ch == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
                for (sr in extRates.take(2)) {
                    for (src in srcListRaw.take(2)) {
                        ladder.add(
                            CaptureTier(
                                id = "EXT_${externalMic.id}_${src}_${sr}_${ch}ch",
                                tierNum = 1,
                                description = "外接麦(${deviceTypeLabel(externalMic.type)}) ${ch}ch ${sr}Hz",
                                source = src,
                                sampleRate = sr,
                                encoding = AudioFormat.ENCODING_PCM_16BIT,
                                channels = ch,
                                channelMask = mask,
                                isIndexMask = false,
                                preferredDeviceId = externalMic.id,
                                experimental = true
                            )
                        )
                    }
                }
            }
        }

        if (policy == MicPolicyOption.AUTO_ADAPTIVE) {
            // T1: 4ch IndexMask (Xiaomi quad mic / multi-ch HAL)
            if (has4ChIdx) {
                if (supportsFloat) {
                    for (src in srcListRaw.take(2)) {
                        ladder.add(
                            CaptureTier(
                                id = "T1_4CH_FLT_$src",
                                tierNum = 1,
                                description = "4麦无损浮点 ${srcLabel(src)}",
                                source = src,
                                sampleRate = 48000,
                                encoding = AudioFormat.ENCODING_PCM_FLOAT,
                                channels = 4,
                                channelMask = 0xF,
                                isIndexMask = true,
                                experimental = true
                            )
                        )
                    }
                }
                for (src in listOf(MediaRecorder.AudioSource.CAMCORDER, srcListRaw.first())) {
                    ladder.add(
                        CaptureTier(
                            id = "T1_4CH_16B_$src",
                            tierNum = 1,
                            description = "4麦阵列 ${srcLabel(src)} 48kHz",
                            source = src,
                            sampleRate = 48000,
                            encoding = AudioFormat.ENCODING_PCM_16BIT,
                            channels = 4,
                            channelMask = 0xF,
                            isIndexMask = true,
                            experimental = true
                        )
                    )
                }
            }

            // T2: 3ch IndexMask
            if (has3ChIdx) {
                for (src in listOf(MediaRecorder.AudioSource.CAMCORDER, srcListRaw.first())) {
                    if (supportsFloat) {
                        ladder.add(
                            CaptureTier(
                                id = "T2_3CH_FLT_$src",
                                tierNum = 2,
                                description = "3麦无损浮点 ${srcLabel(src)}",
                                source = src,
                                sampleRate = 48000,
                                encoding = AudioFormat.ENCODING_PCM_FLOAT,
                                channels = 3,
                                channelMask = 0x7,
                                isIndexMask = true,
                                experimental = true
                            )
                        )
                    }
                    ladder.add(
                        CaptureTier(
                            id = "T2_3CH_16B_$src",
                            tierNum = 2,
                            description = "3麦阵列 ${srcLabel(src)} 48kHz",
                            source = src,
                            sampleRate = 48000,
                            encoding = AudioFormat.ENCODING_PCM_16BIT,
                            channels = 3,
                            channelMask = 0x7,
                            isIndexMask = true,
                            experimental = true
                        )
                    )
                }
            }

            // T3: Dual Physical FRONT | BACK (0x30) + Samsung @:both explicit device binding
            val fbMask = AudioFormat.CHANNEL_IN_FRONT or AudioFormat.CHANNEL_IN_BACK // 0x30
            if (bothBuiltin != null) {
                for (src in srcListRaw.take(2)) {
                    ladder.add(
                        CaptureTier(
                            id = "T3_BOTH_FB_${src}_DEV${bothBuiltin.id}",
                            tierNum = 3,
                            description = "前后双物理麦(@:both) ${srcLabel(src)}",
                            source = src,
                            sampleRate = 48000,
                            encoding = AudioFormat.ENCODING_PCM_16BIT,
                            channels = 2,
                            channelMask = fbMask,
                            isIndexMask = false,
                            preferredDeviceId = bothBuiltin.id,
                            experimental = true
                        )
                    )
                    ladder.add(
                        CaptureTier(
                            id = "T3_BOTH_ST_${src}_DEV${bothBuiltin.id}",
                            tierNum = 3,
                            description = "双麦立体声(@:both) ${srcLabel(src)}",
                            source = src,
                            sampleRate = 48000,
                            encoding = AudioFormat.ENCODING_PCM_16BIT,
                            channels = 2,
                            channelMask = AudioFormat.CHANNEL_IN_STEREO,
                            isIndexMask = false,
                            preferredDeviceId = bothBuiltin.id,
                            experimental = true
                        )
                    )
                }
            }
            if (hasFrontBackMask || bothBuiltin == null) {
                for (src in listOf(MediaRecorder.AudioSource.CAMCORDER, srcListRaw.first())) {
                    ladder.add(
                        CaptureTier(
                            id = "T3_FB_$src",
                            tierNum = 3,
                            description = "前后双麦(FRONT|BACK) ${srcLabel(src)}",
                            source = src,
                            sampleRate = 48000,
                            encoding = AudioFormat.ENCODING_PCM_16BIT,
                            channels = 2,
                            channelMask = fbMask,
                            isIndexMask = false,
                            experimental = true
                        )
                    )
                }
            }

            // T4: STEREO (PCM_FLOAT if supported, then PCM_16BIT) with CAMCORDER / UNPROCESSED
            if (hasStereoMask) {
                if (supportsFloat) {
                    for (src in srcListRaw.take(2)) {
                        ladder.add(
                            CaptureTier(
                                id = "T4_ST_FLT_${src}_48k",
                                tierNum = 4,
                                description = "双麦立体声(Float) ${srcLabel(src)}",
                                source = src,
                                sampleRate = 48000,
                                encoding = AudioFormat.ENCODING_PCM_FLOAT,
                                channels = 2,
                                channelMask = AudioFormat.CHANNEL_IN_STEREO,
                                isIndexMask = false,
                                experimental = true
                            )
                        )
                    }
                }
                for (sr in listOf(48000, 44100)) {
                    for (src in srcListRaw.take(2)) {
                        ladder.add(
                            CaptureTier(
                                id = "T4_ST_16B_${src}_$sr",
                                tierNum = 4,
                                description = "双麦立体声 ${srcLabel(src)} ${sr}Hz",
                                source = src,
                                sampleRate = sr,
                                encoding = AudioFormat.ENCODING_PCM_16BIT,
                                channels = 2,
                                channelMask = AudioFormat.CHANNEL_IN_STEREO,
                                isIndexMask = false,
                                experimental = true
                            )
                        )
                    }
                }
                // T5: STEREO with VOICE_RECOGNITION / MIC
                for (src in listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)) {
                    ladder.add(
                        CaptureTier(
                            id = "T5_ST_16B_${src}_48k",
                            tierNum = 5,
                            description = "通用双声道 ${srcLabel(src)} 48kHz",
                            source = src,
                            sampleRate = 48000,
                            encoding = AudioFormat.ENCODING_PCM_16BIT,
                            channels = 2,
                            channelMask = AudioFormat.CHANNEL_IN_STEREO,
                            isIndexMask = false,
                            experimental = true
                        )
                    )
                }
            }
        } else if (policy == MicPolicyOption.TOP_OR_BACK_ONLY) {
            if (backBuiltin != null) {
                for (src in listOf(MediaRecorder.AudioSource.CAMCORDER, MediaRecorder.AudioSource.MIC)) {
                    ladder.add(
                        CaptureTier(
                            id = "T3_BACK_DEV${backBuiltin.id}_$src",
                            tierNum = 3,
                            description = "指定顶/背麦(@:back) ${srcLabel(src)}",
                            source = src,
                            sampleRate = 48000,
                            encoding = AudioFormat.ENCODING_PCM_16BIT,
                            channels = 1,
                            channelMask = AudioFormat.CHANNEL_IN_MONO,
                            isIndexMask = false,
                            preferredDeviceId = backBuiltin.id,
                            preferredDirection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                                MicrophoneDirection.MIC_DIRECTION_AWAY_FROM_USER else null,
                            experimental = true
                        )
                    )
                }
            }
            ladder.add(
                CaptureTier(
                    id = "T6_CAMCORDER_MONO_48k",
                    tierNum = 6,
                    description = "摄像顶麦单声道 48kHz",
                    source = MediaRecorder.AudioSource.CAMCORDER,
                    sampleRate = 48000,
                    encoding = AudioFormat.ENCODING_PCM_16BIT,
                    channels = 1,
                    channelMask = AudioFormat.CHANNEL_IN_MONO,
                    isIndexMask = false,
                    experimental = true
                )
            )
        } else if (policy == MicPolicyOption.BOTTOM_ONLY && bottomBuiltin != null) {
            ladder.add(
                CaptureTier(
                    id = "T6_BOT_DEV${bottomBuiltin.id}_48k",
                    tierNum = 6,
                    description = "指定底麦(@:bottom) 48kHz",
                    source = MediaRecorder.AudioSource.MIC,
                    sampleRate = 48000,
                    encoding = AudioFormat.ENCODING_PCM_16BIT,
                    channels = 1,
                    channelMask = AudioFormat.CHANNEL_IN_MONO,
                    isIndexMask = false,
                    preferredDeviceId = bottomBuiltin.id,
                    experimental = true
                )
            )
        }

        // T6: Single-channel Unprocessed / Camcorder (no voice DSP distortion)
        for (sr in listOf(48000, 44100)) {
            for (src in srcListRaw.take(2)) {
                ladder.add(
                    CaptureTier(
                        id = "T6_MONO_${src}_$sr",
                        tierNum = 6,
                        description = "单麦原声(${srcLabel(src)}) ${sr}Hz",
                        source = src,
                        sampleRate = sr,
                        encoding = AudioFormat.ENCODING_PCM_16BIT,
                        channels = 1,
                        channelMask = AudioFormat.CHANNEL_IN_MONO,
                        isIndexMask = false,
                        experimental = (src == MediaRecorder.AudioSource.UNPROCESSED)
                    )
                )
            }
        }

        // T7: Generic Voice Recognition / Mic 48k & 44.1k Mono
        for (sr in listOf(48000, 44100)) {
            for (src in listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)) {
                ladder.add(
                    CaptureTier(
                        id = "T7_MONO_${src}_$sr",
                        tierNum = 7,
                        description = "标准兼容单麦(${srcLabel(src)}) ${sr}Hz",
                        source = src,
                        sampleRate = sr,
                        encoding = AudioFormat.ENCODING_PCM_16BIT,
                        channels = 1,
                        channelMask = AudioFormat.CHANNEL_IN_MONO,
                        isIndexMask = false,
                        experimental = false
                    )
                )
            }
        }

        // T8: Rock-bottom 16kHz universal floor (NEVER blacklisted)
        for (src in listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)) {
            ladder.add(
                CaptureTier(
                    id = "T8_FLOOR_${src}_16k",
                    tierNum = 8,
                    description = "通用安全兜底(${srcLabel(src)}) 16kHz",
                    source = src,
                    sampleRate = 16000,
                    encoding = AudioFormat.ENCODING_PCM_16BIT,
                    channels = 1,
                    channelMask = AudioFormat.CHANNEL_IN_MONO,
                    isIndexMask = false,
                    experimental = false
                )
            )
        }

        return ladder.distinctBy { it.id }
    }

    @SuppressLint("MissingPermission")
    fun runCaptureLoop(listener: CaptureStreamListener) {
        running.set(true)
        registerCallbacks()

        try {
            val probeWatchdog = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "AudioProbeWatchdog").apply { isDaemon = true }
            }
            try {
                while (running.get()) {
                    restartRequested.set(false)
                    silencedByCallback = false

                    val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                    val (envSig, unprocProp) = inspectHardwareSummary()
                    val fullLadder = buildLadder(currentPolicy, inputs, unprocProp)
                    val blacklist = blacklistSet()

                    // Put cached healthy tier at front if present and not blacklisted
                    val cachedId = prefs.getString(KEY_CACHED_PREFIX + envSig, null)
                    val ordered = if (cachedId != null && !blacklist.contains(cachedId)) {
                        val hit = fullLadder.find { it.id == cachedId }
                        if (hit != null) listOf(hit) + fullLadder.filter { it.id != cachedId } else fullLadder
                    } else {
                        fullLadder
                    }

                    var openedRecord: AudioRecord? = null
                    var openedTier: CaptureTier? = null
                    val stagedZeroFails = ArrayList<String>()
                    var hitSilencedGate = false
                    val initialPcm16 = ArrayList<ShortArray>(3)
                    val initialPcm16Counts = ArrayList<Int>(3)
                    val initialFloat = ArrayList<FloatArray>(3)
                    val initialFloatCounts = ArrayList<Int>(3)

                    for (tier in ordered) {
                        if (!running.get() || restartRequested.get()) break
                        if (tier.tierNum < 8 && blacklist.contains(tier.id)) {
                            continue
                        }
                        if (isUidRecordSilencedOrBlocked()) {
                            hitSilencedGate = true
                            break
                        }

                        if (tier.experimental) {
                            prefs.edit().putString(KEY_PROBING_SIG, tier.id).commit()
                        }

                        var rec: AudioRecord? = null
                        var nonZeroPackets = 0
                        var fatalMsg = ""
                        var hardDefect = false
                        val watchdogTask = probeWatchdog.schedule({
                            runCatching {
                                Log.w(TAG, "Watchdog timeout (>1200ms) aborting ${tier.id}")
                                rec?.stop()
                                rec?.release()
                            }
                        }, 1200L, TimeUnit.MILLISECONDS)

                        try {
                            rec = buildAudioRecord(tier, inputs)
                            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                                fatalMsg = "STATE_UNINITIALIZED"
                                hardDefect = true
                            } else {
                                currentRecorder = rec
                                rec.startRecording()

                                val probeDeadline = SystemClock.elapsedRealtime() + 850L
                                val framesPerRead = (tier.sampleRate / 50).coerceIn(256, 2048)
                                val bufLen = framesPerRead * tier.channels
                                initialPcm16.clear(); initialPcm16Counts.clear()
                                initialFloat.clear(); initialFloatCounts.clear()

                                while (running.get() && nonZeroPackets < 3 && SystemClock.elapsedRealtime() < probeDeadline) {
                                    if (silencedByCallback || isRecorderSilenced(rec)) {
                                        fatalMsg = "isClientSilenced"
                                        hitSilencedGate = true
                                        break
                                    }
                                    if (tier.isFloat) {
                                        val fb = FloatArray(bufLen)
                                        val r = rec.read(fb, 0, fb.size, AudioRecord.READ_BLOCKING)
                                        if (r < 0) {
                                            fatalMsg = "read_err=$r"
                                            hardDefect = true
                                            break
                                        }
                                        if (r > 0 && hasNonZeroFloat(fb, r)) {
                                            initialFloat.add(fb)
                                            initialFloatCounts.add(r / tier.channels)
                                            nonZeroPackets++
                                        }
                                    } else {
                                        val sb = ShortArray(bufLen)
                                        val r = rec.read(sb, 0, sb.size)
                                        if (r < 0) {
                                            fatalMsg = "read_err=$r"
                                            hardDefect = true
                                            break
                                        }
                                        if (r > 0 && hasNonZeroShort(sb, r)) {
                                            initialPcm16.add(sb)
                                            initialPcm16Counts.add(r / tier.channels)
                                            nonZeroPackets++
                                        }
                                    }
                                }
                                if (fatalMsg.isEmpty() && nonZeroPackets < 3) {
                                    if (silencedByCallback || isRecorderSilenced(rec) || isUidRecordSilencedOrBlocked()) {
                                        fatalMsg = "isClientSilenced"
                                        hitSilencedGate = true
                                    } else if (tier.tierNum < 8) {
                                        fatalMsg = "zeros_only($nonZeroPackets/3)"
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            fatalMsg = "${t.javaClass.simpleName}: ${t.message}"
                            hardDefect = true
                        } finally {
                            watchdogTask.cancel(false)
                            if (tier.experimental) {
                                prefs.edit().remove(KEY_PROBING_SIG).commit()
                            }
                        }

                        if (fatalMsg.isEmpty() && rec != null && (nonZeroPackets >= 3 || tier.tierNum == 8)) {
                            openedRecord = rec
                            openedTier = tier
                            // Only permanently blacklist prior zeros_only tiers IF hardware proved able to produce real non-zero PCM!
                            if (nonZeroPackets >= 3 && stagedZeroFails.isNotEmpty()) {
                                for (badId in stagedZeroFails) addToBlacklist(badId)
                            }
                            break
                        } else {
                            runCatching { rec?.stop() }
                            runCatching { rec?.release() }
                            currentRecorder = null
                            if (tier.tierNum < 8) {
                                if (hardDefect) {
                                    addToBlacklist(tier.id)
                                } else if (fatalMsg.startsWith("zeros_only")) {
                                    stagedZeroFails.add(tier.id)
                                }
                            }
                            DebugDiagnostics.log(
                                DebugLogLevel.WARN, TAG,
                                "降级跳过 T${tier.tierNum}[${tier.id}]: $fatalMsg"
                            )
                            if (hitSilencedGate) break
                        }
                    }

                    if (!running.get()) break
                    if (restartRequested.get()) {
                        runCatching { openedRecord?.stop(); openedRecord?.release() }
                        currentRecorder = null
                        continue
                    }
                    if (hitSilencedGate) {
                        DebugDiagnostics.updateHardware(
                            activeTierLabel = "等待前台/解锁解锁麦克风权限",
                            clientSilenced = true
                        )
                        DebugDiagnostics.log(DebugLogLevel.WARN, TAG, "系统静音/锁屏限制麦克风访问，休眠等待前台解除后自动恢复高阶阵列")
                        listener.onCaptureFatal("锁屏或后台状态下系统暂停麦克风，解锁屏幕回到应用即恢复")
                        // Wait cleanly until resumed/unsilenced rather than thrashing HAL
                        var waited = 0
                        while (running.get() && !restartRequested.get() && waited < 40) {
                            if (!isUidRecordSilencedOrBlocked() && !silencedByCallback) break
                            Thread.sleep(250L)
                            waited++
                        }
                        silencedByCallback = false
                        continue
                    }
                    val rec = openedRecord
                    val tier = openedTier
                    if (rec == null || tier == null) {
                        DebugDiagnostics.log(DebugLogLevel.ERROR, TAG, "全部采集阶梯均失败，等待1.5s后重试")
                        listener.onCaptureFatal("麦克风初始化失败（请确认未被通话/其他应用独占）")
                        Thread.sleep(1500L)
                        continue
                    }

                    // Success! Cache verified tier and publish active microphones
                    prefs.edit().putString(KEY_CACHED_PREFIX + envSig, tier.id).apply()
                    updateActiveMicsTelemetry(rec, tier)
                    DebugDiagnostics.log(
                        DebugLogLevel.MIC, TAG,
                        "采集中 T${tier.tierNum} ${tier.description} | ${tier.channels}ch ${tier.sampleRate}Hz ${tier.encodingLabel}"
                    )

                    listener.onStreamStarted(tier)
                    if (tier.isFloat) {
                        for (i in initialFloat.indices) {
                            listener.onFloatFrames(initialFloat[i], initialFloatCounts[i])
                        }
                    } else {
                        for (i in initialPcm16.indices) {
                            listener.onPcm16Frames(initialPcm16[i], initialPcm16Counts[i])
                        }
                    }

                    // Continuous live streaming loop
                    val framesPerRead = (tier.sampleRate / 25).coerceIn(512, 4096)
                    val sBuf = if (!tier.isFloat) ShortArray(framesPerRead * tier.channels) else ShortArray(0)
                    val fBuf = if (tier.isFloat) FloatArray(framesPerRead * tier.channels) else FloatArray(0)
                    var consecErrs = 0
                    var silenceFrames = 0

                    while (running.get() && !restartRequested.get()) {
                        if (silencedByCallback) {
                            silenceFrames++
                            if (silenceFrames > 15) {
                                DebugDiagnostics.log(
                                    DebugLogLevel.WARN, TAG,
                                    "持续被系统助手/通话静音抢占(${tier.id})，尝试重连/切换采集档位"
                                )
                                break
                            }
                            Thread.sleep(80L)
                            continue
                        } else {
                            silenceFrames = 0
                        }

                        val r = if (tier.isFloat) {
                            rec.read(fBuf, 0, fBuf.size, AudioRecord.READ_BLOCKING)
                        } else {
                            rec.read(sBuf, 0, sBuf.size)
                        }
                        if (r > 0) {
                            consecErrs = 0
                            if (tier.isFloat) {
                                listener.onFloatFrames(fBuf, r / tier.channels)
                            } else {
                                listener.onPcm16Frames(sBuf, r / tier.channels)
                            }
                        } else if (r < 0) {
                            consecErrs++
                            DebugDiagnostics.log(DebugLogLevel.WARN, TAG, "AudioRecord.read 错误码 $r (#$consecErrs)")
                            if (consecErrs >= 5) {
                                break // trigger seamless reconnect/fallback
                            }
                            Thread.sleep(30L)
                        }
                    }

                    runCatching { rec.stop() }
                    runCatching { rec.release() }
                    currentRecorder = null
                }
            } finally {
                probeWatchdog.shutdownNow()
            }
        } finally {
            unregisterCallbacks()
        }
    }

    fun stop() {
        running.set(false)
        restartRequested.set(true)
        runCatching { currentRecorder?.stop() }
    }

    @SuppressLint("MissingPermission")
    private fun buildAudioRecord(tier: CaptureTier, inputs: Array<AudioDeviceInfo>): AudioRecord? {
        // Use positional mask for getMinBufferSize (index masks throw ERROR_BAD_VALUE on some ROMs)
        val probeMask = when {
            tier.isIndexMask || tier.channels >= 2 -> AudioFormat.CHANNEL_IN_STEREO
            else -> AudioFormat.CHANNEL_IN_MONO
        }
        val minBase = AudioRecord.getMinBufferSize(tier.sampleRate, probeMask, tier.encoding)
        val bytesPerFrame = tier.channels * (if (tier.isFloat) 4 else 2)
        val scaledMin = if (minBase > 0) (minBase * tier.channels) / (if (probeMask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1) else 0
        val bufBytes = maxOf(scaledMin * 3, tier.sampleRate * bytesPerFrame / 3)

        val fmtBuilder = AudioFormat.Builder()
            .setSampleRate(tier.sampleRate)
            .setEncoding(tier.encoding)
        if (tier.isIndexMask) {
            fmtBuilder.setChannelIndexMask(tier.channelMask)
        } else {
            fmtBuilder.setChannelMask(tier.channelMask)
        }

        val rec = AudioRecord.Builder()
            .setAudioSource(tier.source)
            .setAudioFormat(fmtBuilder.build())
            .setBufferSizeInBytes(bufBytes)
            .build()

        if (tier.preferredDeviceId != null) {
            val dev = inputs.firstOrNull { it.id == tier.preferredDeviceId }
            if (dev != null) {
                rec.setPreferredDevice(dev)
            }
        }
        if (tier.preferredDirection != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { rec.setPreferredMicrophoneDirection(tier.preferredDirection) }
        }
        return rec
    }

    private fun updateActiveMicsTelemetry(rec: AudioRecord, tier: CaptureTier) {
        var micsDesc = "API ${Build.VERSION.SDK_INT} 不支持 activeMicrophones"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            micsDesc = runCatching {
                val active = rec.activeMicrophones
                if (active.isEmpty()) {
                    "activeMicrophones 为空 (虚拟路由)"
                } else {
                    active.joinToString("\n") { m ->
                        val pos = m.position
                        "id=${m.id} addr=${m.address} loc=${m.location} pos=(${pos.x},${pos.y},${pos.z}) ch=${m.channelMapping.size}"
                    }
                }
            }.getOrElse { "读取失败: ${it.message}" }
        }
        val maskStr = if (tier.isIndexMask) "idx=0x${tier.channelMask.toString(16)}" else "pos=0x${tier.channelMask.toString(16)}"
        DebugDiagnostics.updateHardware(
            activeTierLabel = "T${tier.tierNum} · ${tier.description}",
            captureFormatLabel = "${tier.sourceLabel} · ${tier.sampleRate}Hz · ${tier.channels}ch($maskStr) · ${tier.encodingLabel}",
            clientSilenced = silencedByCallback,
            activeMicsSummary = micsDesc
        )
    }

    private fun registerCallbacks() {
        val devCb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                if (addedDevices.any {
                        it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                            it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                    }) {
                    DebugDiagnostics.log(DebugLogLevel.MIC, TAG, "检测到外接麦克风接入，切换最优路由")
                    restartRequested.set(true)
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                if (removedDevices.any {
                        it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                            it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                    }) {
                    DebugDiagnostics.log(DebugLogLevel.WARN, TAG, "外接麦克风断开，回退至内建多麦阵列")
                    restartRequested.set(true)
                }
            }
        }
        deviceCallback = devCb
        audioManager.registerAudioDeviceCallback(devCb, mainHandler)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val recCb = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                    val rec = currentRecorder ?: return
                    val sid = rec.audioSessionId
                    val mine = configs.firstOrNull { it.clientAudioSessionId == sid } ?: return
                    val silenced = mine.isClientSilenced
                    if (silenced != silencedByCallback) {
                        silencedByCallback = silenced
                        DebugDiagnostics.updateHardware(clientSilenced = silenced)
                        if (silenced) {
                            DebugDiagnostics.log(DebugLogLevel.WARN, TAG, "isClientSilenced=true (麦克风被系统语音助手/通话抢占)")
                        } else {
                            DebugDiagnostics.log(DebugLogLevel.MIC, TAG, "isClientSilenced=false (系统静音抢占已解除)")
                        }
                    }
                }
            }
            recordingCallback = recCb
            audioManager.registerAudioRecordingCallback(recCb, mainHandler)
        }
    }

    private fun isUidRecordSilencedOrBlocked(): Boolean {
        return runCatching {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val uid = android.os.Process.myUid()
            val pkg = context.packageName
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_RECORD_AUDIO, uid, pkg)
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(AppOpsManager.OPSTR_RECORD_AUDIO, uid, pkg)
            }
            mode != AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
    }

    private fun isRecorderSilenced(rec: AudioRecord?): Boolean {
        if (rec == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return runCatching {
            val sid = rec.audioSessionId
            audioManager.activeRecordingConfigurations.any {
                it.clientAudioSessionId == sid && it.isClientSilenced
            }
        }.getOrDefault(false)
    }

    private fun unregisterCallbacks() {
        deviceCallback?.let { runCatching { audioManager.unregisterAudioDeviceCallback(it) } }
        deviceCallback = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            recordingCallback?.let { runCatching { audioManager.unregisterAudioRecordingCallback(it) } }
            recordingCallback = null
        }
    }

    private fun hasNonZeroShort(buf: ShortArray, count: Int): Boolean {
        for (i in 0 until count) {
            if (buf[i].toInt() != 0) return true
        }
        return false
    }

    private fun hasNonZeroFloat(buf: FloatArray, count: Int): Boolean {
        for (i in 0 until count) {
            if (kotlin.math.abs(buf[i]) > 1e-6f) return true
        }
        return false
    }

    private fun srcLabel(src: Int): String = when (src) {
        MediaRecorder.AudioSource.UNPROCESSED -> "UNPROC"
        MediaRecorder.AudioSource.CAMCORDER -> "CAM"
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VREC"
        MediaRecorder.AudioSource.MIC -> "MIC"
        else -> "S$src"
    }

    private fun deviceTypeLabel(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-In"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WiredHeadset"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB-Mic"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB-Headset"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT-SCO"
        AudioDeviceInfo.TYPE_TELEPHONY -> "Telephony"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "Submix"
        else -> "Type($type)"
    }
}
