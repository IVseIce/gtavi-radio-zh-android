package com.gtaviradio.subtitles.tv

import android.content.Context
import android.util.Log
import com.gtaviradio.subtitles.audio.EngineState
import com.gtaviradio.subtitles.audio.RecognitionController
import com.gtaviradio.subtitles.data.ResourcePackManager
import com.gtaviradio.subtitles.data.SubtitleSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

internal class HdmiRecognitionSession(private val context: Context) {
    suspend fun run(render: (TvCaption) -> Unit) {
        Log.i(TAG, "Waiting for Redmi HDMI 2")
        RedmiHdmi2.observeSelection(context).collectLatest { selected ->
            if (selected) recognize(render)
        }
    }

    private suspend fun recognize(render: (TvCaption) -> Unit) {
        val controller = RecognitionController(context, HdmiAudioCapture(context), broadcastCoastSeconds = 3.0)
        try {
            withContext(Dispatchers.IO) {
                val manager = ResourcePackManager(context)
                manager.ensureAllDefaultPacksExtracted()
                val packs = manager.listInstalledPacks()
                controller.loadPacks(packs)
                controller.updateSettings(SubtitleSettings(micGain = 1f, enablePolice = packs.any { it.id == "police" }))
            }
            controller.start()
            controller.uiState.map { state ->
                if (state.isRunning && state.engineState == EngineState.LOCKED) {
                    TvCaption.of(state.zhText, state.srcText)
                } else TvCaption("")
            }.distinctUntilChanged().collect { render(it) }
        } finally {
            render(TvCaption(""))
            withContext(NonCancellable + Dispatchers.IO) {
                controller.release()
                Log.i(TAG, "HDMI recognition released")
            }
        }
    }

    private companion object {
        const val TAG = "GameSubHdmi"
    }
}
