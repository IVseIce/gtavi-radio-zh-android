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
    external fun nativeDestroySession(sessionHandle: Long)
    external fun nativeConfigure(
        sessionHandle: Long,
        silenceDb: Double,
        minVotes: Int,
        margin: Double,
        micGain: Double
    )
    external fun nativeAttachPolicePack(
        sessionHandle: Long,
        fpIndexPath: String,
        packDir: String,
        durations: DoubleArray,
        policeLibIndex: Int
    ): Boolean
    external fun nativeSetPoliceEnabled(sessionHandle: Long, enabled: Boolean)
    external fun nativeReset(sessionHandle: Long)
    external fun nativePushPcm16(sessionHandle: Long, pcm: ShortArray, count: Int)
    external fun nativeStep(sessionHandle: Long, nowSec: Double, outResult: DoubleArray)
}
