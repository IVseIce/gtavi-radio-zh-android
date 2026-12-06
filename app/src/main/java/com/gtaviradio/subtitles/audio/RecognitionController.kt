package com.gtaviradio.subtitles.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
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
    val isRunning: Boolean = false
)

class RecognitionController {
    private val engine = NativeEngine()
    private val _uiState = MutableStateFlow(SubtitleUiState())
    val uiState: StateFlow<SubtitleUiState> = _uiState.asStateFlow()

    private val running = AtomicBoolean(false)
    private var captureThread: Thread? = null
    private var workerThread: Thread? = null

    @Volatile private var indexHandles: LongArray = LongArray(0)
    @Volatile private var sessionHandle: Long = 0L
    @Volatile private var subtitleRepos: List<SubtitleRepository> = emptyList()
    @Volatile private var loadedPacks: List<ResourcePackInfo> = emptyList()
    @Volatile private var loadedSignature: String = ""
    @Volatile private var policePack: ResourcePackInfo? = null
    @Volatile private var policeLibIndex: Int = -1
    @Volatile private var policeDurations: DoubleArray? = null
    @Volatile private var currentSettings = SubtitleSettings()

    // Shared lock state between worker (500ms) and display tick (60ms when locked)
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
    private var monotonicLib = -1
    private var monotonicTrack = -1
    private var monotonicPos = 0.0

    fun loadPacks(packs: List<ResourcePackInfo>) {
        val sig = packs.joinToString(",") { "${it.id}:${it.edition}" }
        if (sig.isNotEmpty() && sig == loadedSignature) {
            return
        }
        stop()
        synchronized(this) {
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
            val repos = ArrayList<SubtitleRepository>(packs.size)
            var foundPolice: ResourcePackInfo? = null
            var foundPoliceIdx = -1
            var foundPoliceDurs: DoubleArray? = null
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
                repos.add(repo)
                Log.i("GameSub", "Loaded pack[$i]: ${pack.id} (${pack.tracks} tracks)")
            }
            subtitleRepos = repos
            indexHandles = regularHandles.toLongArray()
            policePack = foundPolice
            policeLibIndex = foundPoliceIdx
            policeDurations = foundPoliceDurs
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
        val sess = sessionHandle
        if (sess != 0L) {
            engine.nativeConfigure(
                sess,
                settings.silenceDb.toDouble(),
                9,
                1.55,
                settings.micGain.toDouble()
            )
            engine.nativeSetPoliceEnabled(sess, settings.enablePolice)
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (running.get() || (indexHandles.isEmpty() && policePack == null)) return
        val (recorder, sampleRate) = createAudioRecord() ?: run {
            _uiState.value = _uiState.value.copy(
                engineState = EngineState.ERROR,
                statusMessage = "麦克风初始化失败"
            )
            return
        }

        val sess = engine.nativeCreateSession(indexHandles, sampleRate)
        if (sess == 0L) {
            recorder.release()
            _uiState.value = _uiState.value.copy(
                engineState = EngineState.ERROR,
                statusMessage = "识别会话创建失败"
            )
            return
        }
        sessionHandle = sess
        val s = currentSettings
        engine.nativeConfigure(sess, s.silenceDb.toDouble(), 9, 1.55, s.micGain.toDouble())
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
            val buf = ShortArray(2048)
            try {
                recorder.startRecording()
                while (running.get()) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read > 0) {
                        engine.nativePushPcm16(sess, buf, read)
                    } else if (read < 0) {
                        Thread.sleep(20)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }
        }, "AudioCapture").apply { start() }

        workerThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val stepOut = DoubleArray(9)
            var nextStepMs = SystemClock.elapsedRealtime()

            while (running.get()) {
                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs >= nextStepMs) {
                    val nowSec = nowMs / 1000.0
                    engine.nativeStep(sess, nowSec, stepOut)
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
                        if (!sameLockedTrack || posChanged) {
                            lastStampSec = nowSec
                        }
                    }
                    val intervalMs = if (policePack != null && currentSettings.enablePolice) 250L else 500L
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
                    150L
                }
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "RecognitionWorker").apply { start() }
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
                isRunning = true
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
                isRunning = true
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(): Pair<AudioRecord, Int>? {
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.MIC
        )
        val rates = listOf(48000, 16000, 44100)
        for (rate in rates) {
            val minBuf = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) continue
            val bufSize = maxOf(minBuf * 2, rate / 5 * 2) // >=200ms
            for (src in sources) {
                try {
                    val rec = AudioRecord(
                        src,
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                    )
                    if (rec.state == AudioRecord.STATE_INITIALIZED) {
                        Log.i("GameSub", "AudioRecord initialized: source=$src rate=$rate bufBytes=$bufSize")
                        return rec to rate
                    }
                    rec.release()
                } catch (_: Throwable) {
                }
            }
        }
        return null
    }

    fun stop() {
        running.set(false)
        captureThread?.interrupt()
        workerThread?.interrupt()
        captureThread?.join(1000)
        workerThread?.join(1000)
        captureThread = null
        workerThread = null
        val sess = sessionHandle
        if (sess != 0L) {
            sessionHandle = 0L
            engine.nativeDestroySession(sess)
        }
        _uiState.value = _uiState.value.copy(isRunning = false)
    }

    private fun closeResources() {
        val handles = indexHandles
        indexHandles = LongArray(0)
        for (h in handles) {
            if (h != 0L) engine.nativeCloseIndex(h)
        }
        subtitleRepos.forEach { runCatching { it.close() } }
        subtitleRepos = emptyList()
        loadedPacks = emptyList()
    }

    fun release() {
        stop()
        closeResources()
    }
}
