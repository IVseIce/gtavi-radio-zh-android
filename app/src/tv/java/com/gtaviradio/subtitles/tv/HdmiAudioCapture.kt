package com.gtaviradio.subtitles.tv

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.gtaviradio.subtitles.audio.CaptureStreamInput
import com.gtaviradio.subtitles.audio.CaptureStreamListener
import com.gtaviradio.subtitles.audio.CaptureTier

internal class HdmiAudioCapture(private val context: Context) : CaptureStreamInput {
    @Volatile private var recording: AudioRecord? = null

    @SuppressLint("MissingPermission")
    override fun runCaptureLoop(listener: CaptureStreamListener) {
        val audio = context.getSystemService(AudioManager::class.java)
        val hdmi = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_HDMI }
        if (hdmi == null || !RedmiHdmi2.isSelected(context)) {
            listener.onCaptureFatal("HDMI 2 音频输入不可用")
            return
        }

        val channelMask = AudioFormat.CHANNEL_IN_STEREO
        val format = AudioFormat.Builder()
            .setChannelMask(channelMask)
            .setSampleRate(SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        val builder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.UNPROCESSED)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(16384, AudioRecord.getMinBufferSize(
                SAMPLE_RATE, channelMask, AudioFormat.ENCODING_PCM_16BIT
            )))
        if (Build.VERSION.SDK_INT >= 31) builder.setContext(context)
        var recorder: AudioRecord? = null
        try {
            val input = builder.build()
            recorder = input
            recording = input
            check(input.setPreferredDevice(hdmi)) { "HDMI 输入路由被拒绝" }
            input.startRecording()
            SystemClock.sleep(200)
            check(input.routedDevice?.id == hdmi.id) { "实际录音路由不是选定的 HDMI" }
            if (!RedmiHdmi2.isSelected(context) || Thread.currentThread().isInterrupted) return

            listener.onStreamStarted(CaptureTier(
                id = "HDMI2", tierNum = 1, description = "HDMI 2 数字音频",
                source = MediaRecorder.AudioSource.UNPROCESSED, sampleRate = SAMPLE_RATE,
                encoding = AudioFormat.ENCODING_PCM_16BIT, channels = 1,
                channelMask = AudioFormat.CHANNEL_IN_MONO, isIndexMask = false,
                preferredDeviceId = hdmi.id, experimental = false
            ))
            Log.i(TAG, "HDMI 2, input=${hdmi.id}, session=${input.audioSessionId}, PCM 48000 Hz stereo")

            val stereo = ShortArray(3840)
            val mono = ShortArray(stereo.size / 2)
            var measuredFrames = 0
            var measuredPeak = 0
            var nextMeasurement = SystemClock.elapsedRealtime() + 2000
            while (!Thread.currentThread().isInterrupted && RedmiHdmi2.isSelected(context)) {
                val count = input.read(stereo, 0, stereo.size, AudioRecord.READ_NON_BLOCKING)
                if (count < 0) {
                    if (recording === input) listener.onCaptureFatal("HDMI 读取失败 ($count)")
                    return
                }
                if (!RedmiHdmi2.isSelected(context) || recording !== input) return
                if (input.routedDevice?.id != hdmi.id) {
                    listener.onCaptureFatal("HDMI 音频路由已断开")
                    return
                }
                val frames = count / 2
                for (i in 0 until frames) {
                    val sample = (stereo[2 * i].toInt() + stereo[2 * i + 1].toInt()) / 2
                    mono[i] = sample.toShort()
                    measuredPeak = maxOf(measuredPeak, kotlin.math.abs(sample))
                }
                if (frames > 0 && recording === input) listener.onPcm16Frames(mono, frames)
                measuredFrames += frames
                val now = SystemClock.elapsedRealtime()
                if (now >= nextMeasurement) {
                    val silenced = if (Build.VERSION.SDK_INT >= 29) {
                        input.activeRecordingConfiguration?.isClientSilenced
                    } else null
                    Log.d(TAG, "HDMI frames=$measuredFrames, peak=$measuredPeak, systemSilenced=$silenced")
                    measuredFrames = 0
                    measuredPeak = 0
                    nextMeasurement = now + 2000
                }
                SystemClock.sleep(12)
            }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "HDMI 2 capture unavailable", failure)
            listener.onCaptureFatal(failure.message ?: "HDMI 2 录音失败")
        } finally {
            recorder?.release()
            recording = null
        }
    }

    override fun stop() {
        val active = recording
        recording = null
        runCatching { active?.stop() }
    }

    companion object {
        private const val TAG = "GameSubHdmi"
        private const val SAMPLE_RATE = 48000
    }
}
