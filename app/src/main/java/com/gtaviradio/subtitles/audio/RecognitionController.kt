package com.gtaviradio.subtitles.audio

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.gtaviradio.subtitles.data.ResourcePackInfo
import com.gtaviradio.subtitles.data.SubtitleCue
import com.gtaviradio.subtitles.data.SubtitleRepository
import com.gtaviradio.subtitles.data.SubtitleSettings
import com.gtaviradio.subtitles.engine.NativeEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

enum class EngineState(val label: String) {
    LOADING("加载索引中"),
    SEARCHING("监听中"),
    SWITCHING("切换节目中"),
    LOCKED("已锁定"),
    LOST("信号丢失"),
    ERROR("错误")
}

data class SubtitleUiState(
    val engineState: EngineState = EngineState.LOADING,
    val statusMessage: String = "正在初始化...",
    val stationName: String = "",
    val trackTitle: String = "",
    val libIndex: Int = 0,
    val trackN: Int = 0,
    val cues: List<SubtitleCue> = emptyList(),
    val activeCueIndex: Int = -1,
    val zhText: String = "",
    val srcText: String = "",
    val speaker: String = "",
    val levelDb: Float = -100f,
    val matchMs: Float = 0f,
    val votes: Int = 0,
    val confidence: Float = 0f,
    val packName: String = "",
    val isRunning: Boolean = false,
    val activeDomainTag: String = "",
    val hardwareSummaryBadge: String = ""
)

interface CaptureStreamInput {
    fun runCaptureLoop(listener: CaptureStreamListener)
    fun stop()
}

class RecognitionController(
    context: Context,
    private val captureInput: CaptureStreamInput? = null,
    private val broadcastCoastSeconds: Double = 12.0
) {
    private val engine = NativeEngine()
    private val captureManager = AudioCaptureManager(context.applicationContext)
    private val _uiState = MutableStateFlow(SubtitleUiState())
    val uiState: StateFlow<SubtitleUiState> = _uiState.asStateFlow()

    private val running = AtomicBoolean(false)
    private var captureThread: Thread? = null
    private var workerThread: Thread? = null

    @Volatile private var indexHandles: LongArray = LongArray(0)
    @Volatile private var libRoles: IntArray = IntArray(0)
    private var sessionHandle: Long = 0L
    @Volatile private var activeSampleRate: Int = 0
    @Volatile private var activeChannels: Int = 0
    @Volatile private var subtitleRepos: List<SubtitleRepository> = emptyList()
    @Volatile private var loadedPacks: List<ResourcePackInfo> = emptyList()
    @Volatile private var loadedSignature: String = ""
    @Volatile private var policePack: ResourcePackInfo? = null
    @Volatile private var policeLibIndex: Int = -1
    @Volatile private var policeDurations: DoubleArray? = null
    @Volatile private var npcConversationsPath: String? = null
    @Volatile private var currentSettings = SubtitleSettings()
    @Volatile private var activeTierBadge: String = ""

    // PCM and recognition can run together, but a session must outlive every JNI call using it.
    private val sessionLock = ReentrantReadWriteLock(true)

    // Shared lock state between worker and display tick (60ms interpolation)
    private val stateLock = Any()
    private var lastEngineState = EngineState.SEARCHING
    private var lastLibIndex = 0
    private var lastTrackN = 0
    private var lastPosSec = 0.0
    private var lastStampSec = 0.0
    private var lastLevelDb = -100f
    private var lastMatchMs = 0f
    private var lastVotes = 0
    private var lastConfidence = 0f
    private var lastActiveDomain = 0
    private var lastMatchStage = 0
    private var lastHitViewId = 0
    private var lastEffChannels = 1
    private var lastPhysChannels = 1
    private var lastFakeStereo = false
    private var lastTauSamples = 0.0
    private var lastTauMs = 0.0
    private var lastCoherence = 0.0
    private var lastVoiceSnrDb = 0.0
    private var lastStepEmaMs = 0.0
    private var lastThrottleLevel = 0
    private var lastWorkerThreads = 1
    private var lastCtxActive = false
    private var lastCtxSlot = 0
    private var monotonicLib = -1
    private var monotonicTrack = -1
    private var monotonicPos = 0.0

    fun loadPacks(packs: List<ResourcePackInfo>) {
        val sig = packs.joinToString(",") { "${it.id}:${it.edition}:${it.conversationsFile != null}" }
        synchronized(this) {
            if (sig.isNotEmpty() && sig == loadedSignature) {
                return
            }
            stop()
            loadedSignature = sig
            closeResources()
            if (packs.isEmpty()) {
                _uiState.value = _uiState.value.copy(
                    engineState = EngineState.ERROR,
                    statusMessage = "未启用任何识别资源库",
                    packName = ""
                )
                return
            }
            val names = packs.joinToString(" + ") { it.name }
            _uiState.value = _uiState.value.copy(
                engineState = EngineState.LOADING,
                statusMessage = "正在映射 ${packs.size} 个指纹索引...",
                packName = names
            )
            val regularHandles = ArrayList<Long>(packs.size)
            val regularRoles = ArrayList<Int>(packs.size)
            val repos = ArrayList<SubtitleRepository>(packs.size)
            var foundPolice: ResourcePackInfo? = null
            var foundPoliceIdx = -1
            var foundPoliceDurs: DoubleArray? = null
            var foundConvPath: String? = null

            for (i in packs.indices) {
                val pack = packs[i]
                val repo = SubtitleRepository(pack.subtitlesDbFile)
                val durations = repo.loadAllTrackDurations()
                if (pack.id == "police") {
                    foundPolice = pack
                    foundPoliceIdx = i
                    foundPoliceDurs = durations
                    repos.add(repo)
                    Log.i("GameSub", "Prepared external police pack[$i]: ${pack.tracks} tracks")
                    continue
                }
                val idx = engine.nativeOpenIndex(pack.fpIndexFile.absolutePath)
                if (idx == 0L) {
                    repo.close()
                    repos.forEach { it.close() }
                    regularHandles.forEach { engine.nativeCloseIndex(it) }
                    _uiState.value = _uiState.value.copy(
                        engineState = EngineState.ERROR,
                        statusMessage = "无法加载 ${pack.name} 索引"
                    )
                    return
                }
                engine.nativeSetTrackDurations(idx, durations)
                regularHandles.add(idx)
                regularRoles.add(if (pack.id == "npc") 1 else 0)
                repos.add(repo)
                if (pack.id == "npc") {
                    foundConvPath = pack.conversationsFile?.absolutePath
                }
                Log.i("GameSub", "Loaded pack[$i]: ${pack.id} (${pack.tracks} tracks)")
            }
            subtitleRepos = repos
            indexHandles = regularHandles.toLongArray()
            libRoles = regularRoles.toIntArray()
            policePack = foundPolice
            policeLibIndex = foundPoliceIdx
            policeDurations = foundPoliceDurs
            npcConversationsPath = foundConvPath
            loadedPacks = packs
            _uiState.value = _uiState.value.copy(
                engineState = EngineState.SEARCHING,
                statusMessage = "监听中",
                packName = names
            )
        }
    }

    fun updateSettings(settings: SubtitleSettings) {
        currentSettings = settings
        captureManager.setPolicy(settings.micPolicy)
        sessionLock.write {
            val sess = sessionHandle
            if (sess != 0L) {
                engine.nativeConfigure(
                    sess,
                    settings.silenceDb.toDouble(),
                    9,
                    1.55,
                    settings.micGain.toDouble(),
                    broadcastCoastSeconds
                )
                engine.nativeConfigureAdvanced(
                    sess,
                    settings.sensitivityLevel.code,
                    settings.micPolicy.code
                )
                engine.nativeSetPoliceEnabled(sess, settings.enablePolice)
            }
        }
    }

    fun resetAudioProbeCache() {
        captureManager.clearProbeCacheAndRestart()
    }

    fun onForegroundResumed() {
        captureManager.onForegroundResumed()
    }

    @Synchronized
    fun start() {
        if (running.get() || (indexHandles.isEmpty() && policePack == null)) return

        captureManager.setPolicy(currentSettings.micPolicy)
        running.set(true)
        synchronized(stateLock) {
            lastEngineState = EngineState.SEARCHING
            lastLibIndex = 0
            lastTrackN = 0
            lastPosSec = 0.0
            lastStampSec = 0.0
        }

        captureThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val listener = object : CaptureStreamListener {
                override fun onStreamStarted(tier: CaptureTier) {
                    activeTierBadge = "${tier.sampleRate / 1000}k·${tier.channels}ch"
                    ensureNativeSessionForStream(tier.sampleRate, tier.channels)
                }

                override fun onPcm16Frames(samples: ShortArray, frames: Int) {
                    sessionLock.read {
                        val s = sessionHandle
                        if (running.get() && s != 0L && frames > 0) {
                            engine.nativePushInterleavedPcm16(s, samples, frames)
                        }
                    }
                }

                override fun onFloatFrames(samples: FloatArray, frames: Int) {
                    sessionLock.read {
                        val s = sessionHandle
                        if (running.get() && s != 0L && frames > 0) {
                            engine.nativePushInterleavedFloat(s, samples, frames)
                        }
                    }
                }

                override fun onCaptureFatal(message: String) {
                    _uiState.value = _uiState.value.copy(
                        engineState = EngineState.ERROR,
                        statusMessage = message
                    )
                }
            }
            if (captureInput != null) {
                captureInput.runCaptureLoop(listener)
            } else {
                captureManager.runCaptureLoop(listener)
            }
        }, "AudioCapture").apply { start() }

        workerThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val stepOut = DoubleArray(24)
            var nextStepMs = SystemClock.elapsedRealtime()
            var debugTick = 0

            while (running.get()) {
                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs >= nextStepMs) {
                    val nowSec = nowMs / 1000.0
                    val report = sessionLock.read {
                        val sess = sessionHandle
                        if (!running.get() || sess == 0L) return@read null
                        engine.nativeStep(sess, nowSec, stepOut)
                        if (++debugTick % 2 == 0) engine.nativeDrainDebugReport(sess) else ""
                    }
                    if (report != null) {
                        val st = when (stepOut[0].toInt()) {
                            1 -> EngineState.SWITCHING
                            2 -> EngineState.LOCKED
                            3 -> EngineState.LOST
                            else -> EngineState.SEARCHING
                        }
                        val newTrackN = stepOut[1].toInt()
                        val newPosSec = stepOut[2]
                        val newLibIdx = stepOut[8].toInt()
                        synchronized(stateLock) {
                            val sameLockedTrack = st == EngineState.LOCKED &&
                                lastEngineState == EngineState.LOCKED &&
                                newLibIdx == lastLibIndex &&
                                newTrackN == lastTrackN
                            val posChanged = kotlin.math.abs(newPosSec - lastPosSec) > 1e-4
                            lastEngineState = st
                            lastTrackN = newTrackN
                            lastPosSec = newPosSec
                            lastConfidence = stepOut[3].toFloat()
                            lastVotes = stepOut[4].toInt()
                            lastLevelDb = stepOut[5].toFloat()
                            lastMatchMs = stepOut[6].toFloat()
                            lastLibIndex = newLibIdx
                            lastActiveDomain = stepOut[9].toInt()
                            lastMatchStage = stepOut[10].toInt()
                            lastHitViewId = stepOut[11].toInt()
                            lastEffChannels = stepOut[12].toInt()
                            lastPhysChannels = stepOut[13].toInt()
                            lastFakeStereo = stepOut[14] >= 0.5
                            lastTauSamples = stepOut[15]
                            lastTauMs = stepOut[16]
                            lastCoherence = stepOut[17]
                            lastVoiceSnrDb = stepOut[18]
                            lastStepEmaMs = stepOut[19]
                            lastThrottleLevel = stepOut[20].toInt()
                            lastWorkerThreads = stepOut[21].toInt()
                            lastCtxActive = stepOut[22] >= 0.5
                            lastCtxSlot = stepOut[23].toInt()
                            if (!sameLockedTrack || posChanged) {
                                lastStampSec = nowSec
                            }
                        }

                        if (debugTick % 2 == 0) {
                            publishDebugTelemetry(report)
                        }
                    }

                    val s = currentSettings
                    val intervalMs = when {
                        policePack != null && s.enablePolice -> 250L
                        s.sensitivityLevel.code == 2 -> 420L
                        else -> 500L
                    }
                    nextStepMs += intervalMs
                    if (nextStepMs <= nowMs) {
                        nextStepMs = nowMs + intervalMs
                    }
                }

                publishUiTick()
                val sleepMs = if (lastEngineState == EngineState.LOCKED) {
                    60L
                } else if (policePack != null && currentSettings.enablePolice) {
                    80L
                } else {
                    140L
                }
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "RecognitionWorker").apply { start() }
    }

    private fun ensureNativeSessionForStream(sampleRate: Int, channels: Int) {
        sessionLock.write {
            if (!running.get()) return
            if (sessionHandle != 0L && activeSampleRate == sampleRate && activeChannels == channels) {
                return
            }
            val old = sessionHandle
            sessionHandle = 0L
            if (old != 0L) {
                engine.nativeDestroySession(old)
            }

            val sess = engine.nativeCreateSessionEx(indexHandles, libRoles, sampleRate, channels)
            if (sess == 0L) {
                _uiState.value = _uiState.value.copy(
                    engineState = EngineState.ERROR,
                    statusMessage = "识别会话创建失败"
                )
                return
            }
            val s = currentSettings
            engine.nativeConfigure(sess, s.silenceDb.toDouble(), 9, 1.55, s.micGain.toDouble(), broadcastCoastSeconds)
            engine.nativeConfigureAdvanced(sess, s.sensitivityLevel.code, s.micPolicy.code)

            val convPath = npcConversationsPath
            if (!convPath.isNullOrBlank()) {
                val cOk = engine.nativeAttachNpcConversations(sess, convPath)
                Log.i("GameSub", "Attached GSCNV1 conversations ok=$cOk")
            }

            val pol = policePack
            val polDurs = policeDurations
            if (pol != null && polDurs != null && policeLibIndex >= 0) {
                val ok = engine.nativeAttachPolicePack(
                    sess,
                    pol.fpIndexFile.absolutePath,
                    pol.packDir.absolutePath,
                    polDurs,
                    policeLibIndex
                )
                engine.nativeSetPoliceEnabled(sess, ok && s.enablePolice)
                Log.i("GameSub", "Attached police pack ok=$ok enabled=${s.enablePolice}")
            }

            activeSampleRate = sampleRate
            activeChannels = channels
            sessionHandle = sess
        }
    }

    private fun publishDebugTelemetry(nativeReport: String) {
        val s = currentSettings
        val stageName = stageNameOf(lastMatchStage)
        val viewName = when {
            lastEffChannels >= 2 && lastHitViewId == 0 -> "Beam_GCC"
            lastEffChannels >= 2 && lastHitViewId == 1 -> "Beam_Coh"
            else -> "Ch$lastHitViewId"
        }
        val trkSummary = if (lastEngineState == EngineState.LOCKED && lastTrackN > 0) {
            "lib=$lastLibIndex trk=#$lastTrackN pos=${String.format("%.2f", lastPosSec)}s votes=$lastVotes"
        } else {
            "未锁定"
        }
        val ctxText = if (lastCtxActive) "已锚定 · 槽位 #$lastCtxSlot" else "待触发"

        DebugDiagnostics.updateEngine(
            sensitivityLabel = s.sensitivityLevel.label,
            micPolicyLabel = s.micPolicy.label,
            silenceDb = s.silenceDb,
            micGain = s.micGain,
            syncOffsetMs = s.syncOffsetMs,
            loadedPacksSummary = loadedPacks.joinToString(", ") { "${it.id}(${it.tracks})" },
            workerThreads = lastWorkerThreads,
            throttleLevel = lastThrottleLevel,
            stepEmaMs = lastStepEmaMs,
            lastStepMs = lastMatchMs.toDouble(),
            physicalChannels = lastPhysChannels,
            effectiveChannels = lastEffChannels,
            fakeStereo = lastFakeStereo,
            tauSamples = lastTauSamples,
            tauMs = lastTauMs,
            coherence = lastCoherence,
            rawLevelDb = lastLevelDb.toDouble(),
            voiceSnrDb = lastVoiceSnrDb,
            activeDomain = if (lastActiveDomain == 1) "FG 前景语音" else "BG 背景电台",
            engineStateLabel = lastEngineState.name,
            hitViewName = viewName,
            matchStageName = stageName,
            activeTrackSummary = trkSummary,
            ctxSummary = ctxText,
            nativeReportRaw = nativeReport
        )
    }

    private fun stageNameOf(stage: Int): String = when (stage) {
        0 -> "Fast2.35s"
        1 -> "Long4.5s"
        2 -> "EQ4Band"
        3 -> "MCRA"
        4 -> "DenseCont"
        5 -> "CtxScoped"
        6 -> "CtxPred"
        7 -> "PoliceWVT1"
        8 -> "PoliceHPF650"
        9 -> "PoliceSPF1"
        10 -> "PoliceEnvNCC"
        else -> "Stage$stage"
    }

    private fun publishUiTick() {
        val st: EngineState
        val libIdx: Int
        val trackN: Int
        val posSec: Double
        val stampSec: Double
        val levelDb: Float
        val matchMs: Float
        val votes: Int
        val conf: Float
        val domain: Int
        val effCh: Int
        val fakeSt: Boolean

        synchronized(stateLock) {
            st = lastEngineState
            libIdx = lastLibIndex
            trackN = lastTrackN
            posSec = lastPosSec
            stampSec = lastStampSec
            levelDb = lastLevelDb
            matchMs = lastMatchMs
            votes = lastVotes
            conf = lastConfidence
            domain = lastActiveDomain
            effCh = lastEffChannels
            fakeSt = lastFakeStereo
        }

        val hwBadge = buildString {
            append(activeTierBadge)
            if (effCh >= 2) append("·阵$effCh") else if (fakeSt) append("·镜像合并")
        }

        val repos = subtitleRepos
        val repo = repos.getOrNull(libIdx)
        val settings = currentSettings
        val packNames = loadedPacks.joinToString(" + ") { it.name }
        if (st == EngineState.LOCKED && trackN > 0 && repo != null) {
            val nowSec = SystemClock.elapsedRealtime() / 1000.0
            var interpPos = posSec + (nowSec - stampSec) + (settings.syncOffsetMs / 1000.0)
            if (libIdx == monotonicLib && trackN == monotonicTrack) {
                if (interpPos < monotonicPos && (monotonicPos - interpPos) < 1.5) {
                    interpPos = monotonicPos
                } else {
                    monotonicPos = interpPos
                }
            } else {
                monotonicLib = libIdx
                monotonicTrack = trackN
                monotonicPos = interpPos
            }
            val track = repo.getTrack(trackN)
            val cues = repo.getTrackCues(trackN)
            val activeIdx = repo.findActiveCueIndex(cues, interpPos)
            val cue = if (activeIdx >= 0 && interpPos < cues[activeIdx].endSec) cues[activeIdx] else null
            val station = when {
                track == null -> ""
                track.stationZh.isNotEmpty() && track.stationEn.isNotEmpty() ->
                    "${track.stationZh} · ${track.stationEn}"
                track.stationZh.isNotEmpty() -> track.stationZh
                track.stationEn.isNotEmpty() -> track.stationEn
                else -> track.title
            }
            val domainTag = if (domain == 1) "前景" else ""
            _uiState.value = SubtitleUiState(
                engineState = st,
                statusMessage = station.ifEmpty { "已锁定" },
                stationName = station,
                trackTitle = track?.title ?: "",
                libIndex = libIdx,
                trackN = trackN,
                cues = cues,
                activeCueIndex = activeIdx,
                zhText = cue?.zhText ?: "",
                srcText = cue?.srcText ?: "",
                speaker = cue?.speaker ?: "",
                levelDb = levelDb,
                matchMs = matchMs,
                votes = votes,
                confidence = conf,
                packName = packNames,
                isRunning = true,
                activeDomainTag = domainTag,
                hardwareSummaryBadge = hwBadge
            )
        } else {
            _uiState.value = SubtitleUiState(
                engineState = st,
                statusMessage = st.label,
                stationName = "",
                trackTitle = "",
                libIndex = 0,
                trackN = 0,
                cues = emptyList(),
                activeCueIndex = -1,
                zhText = "",
                srcText = "",
                speaker = "",
                levelDb = levelDb,
                matchMs = matchMs,
                votes = votes,
                confidence = conf,
                packName = packNames,
                isRunning = true,
                activeDomainTag = "",
                hardwareSummaryBadge = hwBadge
            )
        }
    }

    @Synchronized
    fun stop() {
        running.set(false)
        captureManager.stop()
        captureInput?.stop()
        captureThread?.interrupt()
        workerThread?.interrupt()
        if (captureInput != null) {
            // HDMI shutdown runs on Dispatchers.IO. Finish both workers before closing the packs.
            captureThread?.join()
            workerThread?.join()
        } else {
            runCatching { captureThread?.join(900) }
            runCatching { workerThread?.join(800) }
        }
        captureThread = null
        workerThread = null
        sessionLock.write {
            val sess = sessionHandle
            sessionHandle = 0L
            activeSampleRate = 0
            activeChannels = 0
            if (sess != 0L) {
                engine.nativeDestroySession(sess)
            }
        }
        _uiState.value = _uiState.value.copy(isRunning = false)
    }

    @Synchronized
    fun release() {
        stop()
        closeResources()
    }

    private fun closeResources() {
        val handles = indexHandles
        indexHandles = LongArray(0)
        handles.forEach { engine.nativeCloseIndex(it) }
        val repos = subtitleRepos
        subtitleRepos = emptyList()
        repos.forEach { it.close() }
        policePack = null
        policeDurations = null
        policeLibIndex = -1
        npcConversationsPath = null
        loadedPacks = emptyList()
        loadedSignature = ""
    }
}
