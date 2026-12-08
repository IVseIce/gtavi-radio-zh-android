package com.gtaviradio.subtitles.network

import android.util.Log
import com.gtaviradio.subtitles.audio.SubtitleUiState
import com.gtaviradio.subtitles.data.LanguageMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicLong

class LanSubtitleSender {
    private val sequence = AtomicLong()

    suspend fun forward(address: InetAddress, language: LanguageMode, states: Flow<SubtitleUiState>) {
        withContext(Dispatchers.IO) {
            try {
                DatagramSocket().use { socket ->
                    socket.broadcast = false
                    try {
                        states.map { state ->
                            if (!state.isRunning) return@map Caption()
                            when (language) {
                                LanguageMode.BILINGUAL -> Caption(state.zhText, state.srcText)
                                LanguageMode.ZH_ONLY -> Caption(state.zhText)
                                LanguageMode.EN_ONLY -> Caption(state.srcText)
                            }
                        }.distinctUntilChanged().collectLatest { caption ->
                            val visible = caption.text.isNotBlank() || caption.source.isNotBlank()
                            sendSafely(socket, address, caption, if (visible) 5000 else 500)
                            while (visible) {
                                delay(1800)
                                sendSafely(socket, address, caption, 5000)
                            }
                        }
                    } finally {
                        withContext(NonCancellable) { sendSafely(socket, address, Caption(), 500) }
                    }
                }
            } catch (failure: IOException) {
                Log.w(TAG, "Could not open the LAN subtitle sender", failure)
            }
        }
    }

    suspend fun sendTest(address: InetAddress): Boolean = withContext(Dispatchers.IO) {
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = false
                send(socket, address, Caption("局域网字幕测试", "LAN subtitle test"), 5000)
            }
            true
        } catch (failure: IOException) {
            Log.w(TAG, "Could not send the LAN subtitle test", failure)
            false
        }
    }

    private fun sendSafely(socket: DatagramSocket, address: InetAddress, caption: Caption, durationMs: Int) {
        try {
            send(socket, address, caption, durationMs)
        } catch (failure: IOException) {
            Log.w(TAG, "Could not send a LAN subtitle", failure)
        }
    }

    private fun send(socket: DatagramSocket, address: InetAddress, caption: Caption, durationMs: Int) {
        val number = sequence.updateAndGet { maxOf(it + 1, System.currentTimeMillis()) }
        val data = JSONObject()
            .put("sequence", number)
            .put("text", caption.text.forPacket())
            .put("source", caption.source.forPacket())
            .put("durationMs", durationMs)
            .toString().toByteArray(Charsets.UTF_8)
        socket.send(DatagramPacket(data, data.size, address, PORT))
    }

    private fun String.forPacket(): String {
        val clean = trim().filterNot { it.isISOControl() && it != '\n' && it != '\t' }
        val count = clean.codePointCount(0, clean.length)
        return if (count <= MAX_CODE_POINTS) clean
        else clean.substring(0, clean.offsetByCodePoints(0, MAX_CODE_POINTS - 1)) + '…'
    }

    private data class Caption(val text: String = "", val source: String = "")

    companion object {
        private const val PORT = 18765
        private const val TAG = "LanSubtitleSender"
        // Leave room for both lines, including characters escaped by the JSON encoder.
        private const val MAX_CODE_POINTS = 90

        fun parseAddress(value: String): InetAddress? {
            val parts = value.trim().split('.')
            if (parts.size != 4 || parts.any { !it.matches(OCTET) }) return null
            val octets = parts.map(String::toInt)
            if (octets.any { it > 255 }) return null
            return InetAddress.getByAddress(octets.map(Int::toByte).toByteArray())
                .takeIf { it.isSiteLocalAddress }
        }

        private val OCTET = Regex("[0-9]{1,3}")
    }
}
