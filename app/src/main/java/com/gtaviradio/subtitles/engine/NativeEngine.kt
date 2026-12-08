package com.gtaviradio.subtitles.engine

class NativeEngine {
    companion object {
        init {
            System.loadLibrary("gamesub_engine")
        }
    }

    external fun nativeOpenIndex(fpIndexPath: String): Long
    external fun nativeSetTrackDurations(indexHandle: Long, durations: DoubleArray)
    external fun nativeCloseIndex(indexHandle: Long)

    external fun nativeCreateSession(indexHandles: LongArray, inputSampleRate: Int): Long
    external fun nativeCreateSessionEx(
        indexHandles: LongArray,
        libRoles: IntArray,
        inputSampleRate: Int,
        channels: Int
    ): Long

    external fun nativeDestroySession(sessionHandle: Long)
    external fun nativeConfigure(
        sessionHandle: Long,
        silenceDb: Double,
        minVotes: Int,
        margin: Double,
        micGain: Double,
        broadcastCoastSeconds: Double
    )
    external fun nativeConfigureAdvanced(
        sessionHandle: Long,
        sensitivityMode: Int,
        micPolicy: Int
    )
    external fun nativeAttachPolicePack(
        sessionHandle: Long,
        fpIndexPath: String,
        packDir: String,
        durations: DoubleArray,
        policeLibIndex: Int
    ): Boolean
    external fun nativeAttachNpcConversations(sessionHandle: Long, convBinPath: String): Boolean
    external fun nativeSetPoliceEnabled(sessionHandle: Long, enabled: Boolean)
    external fun nativeReset(sessionHandle: Long)
    external fun nativePushPcm16(sessionHandle: Long, pcm: ShortArray, count: Int)
    external fun nativePushInterleavedPcm16(sessionHandle: Long, pcm: ShortArray, frames: Int)
    external fun nativePushInterleavedFloat(sessionHandle: Long, pcm: FloatArray, frames: Int)
    external fun nativeStep(sessionHandle: Long, nowSec: Double, outResult: DoubleArray)
    external fun nativeDrainDebugReport(sessionHandle: Long): String
}
