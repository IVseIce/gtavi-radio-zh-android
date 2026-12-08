package com.gtaviradio.subtitles.tv

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class TvSubtitleService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs by lazy { TvMode.preferences(this) }
    private val renderer by lazy { CaptionRenderer(this) }
    private val selectedMode = MutableStateFlow(TvMode.OFF)
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == TvMode.KEY) selectedMode.value = TvMode.read(prefs)
    }
    private var worker: Job? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (worker != null) return
        prefs.registerOnSharedPreferenceChangeListener(listener)
        selectedMode.value = TvMode.read(prefs)
        worker = scope.launch {
            selectedMode.collectLatest { mode ->
                try {
                    when (mode) {
                        TvMode.OFF -> Unit
                        TvMode.LAN -> TvLanReceiver.captions().collect { cue ->
                            renderer.show(cue.caption, cue.durationMs)
                        }
                        TvMode.HDMI -> {
                            if (RedmiHdmi2.isSupported() &&
                                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                            ) {
                                HdmiRecognitionSession(applicationContext).run { renderer.show(it) }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.e(TAG, "Subtitle source failed: ${mode.name}", failure)
                    prefs.edit().putString(TvMode.KEY, TvMode.OFF.name).apply()
                } finally {
                    renderer.clear()
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = renderer.clear()

    override fun onDestroy() {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
        scope.cancel()
        renderer.clear()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "GameSubTv"
    }
}
