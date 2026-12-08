package com.gtaviradio.subtitles.tv

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import org.json.JSONException
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

internal object TvLanReceiver {
    private const val PORT = 18765
    private const val MAX_BYTES = 1200
    private const val TAG = "GameSubTvLan"

    data class Message(val sequence: Long, val caption: TvCaption, val durationMs: Long)

    fun captions() = flow {
        DatagramSocket(PORT).use { socket ->
            socket.soTimeout = 400
            val buffer = ByteArray(MAX_BYTES + 1)
            val packet = DatagramPacket(buffer, buffer.size)
            var sender: InetAddress? = null
            var sequence = -1L
            var occupiedUntil = 0L
            Log.i(TAG, "Listening for subtitles on UDP $PORT")
            while (currentCoroutineContext().isActive) {
                packet.length = buffer.size
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val peer = packet.address
                if (!peer.isSiteLocalAddress) continue
                val now = SystemClock.elapsedRealtime()
                if (peer != sender && now < occupiedUntil) continue
                val message = decode(packet) ?: continue
                if (peer == sender && message.sequence <= sequence) continue
                if (peer != sender && message.caption.text.isBlank()) continue
                sender = peer
                sequence = message.sequence
                occupiedUntil = if (message.caption.text.isEmpty()) now else now + message.durationMs
                emit(message)
            }
        }
    }.flowOn(Dispatchers.IO)

    private fun decode(packet: DatagramPacket): Message? {
        if (packet.length > MAX_BYTES) return null
        return try {
            val json = JSONObject(String(packet.data, packet.offset, packet.length, Charsets.UTF_8))
            val sequence = json.optLong("sequence", -1)
            val text = json.opt("text") as? String ?: return null
            val source = json.opt("source") as? String ?: ""
            val durationMs = json.optLong("durationMs", 5000).coerceIn(500, 15_000)
            if (sequence < 0) null else Message(sequence, TvCaption.of(text, source), durationMs)
        } catch (_: JSONException) {
            null
        }
    }
}
