package com.gtaviradio.subtitles.data

import android.database.sqlite.SQLiteDatabase
import java.io.File

data class TrackInfo(
    val n: Int,
    val id: String,
    val title: String,
    val duration: Double,
    val stationZh: String,
    val stationEn: String,
    val category: String
)

data class SubtitleCue(
    val startSec: Double,
    val endSec: Double,
    val srcText: String,
    val zhText: String,
    val speaker: String
)

class SubtitleRepository(dbFile: File) : AutoCloseable {
    private val db: SQLiteDatabase = SQLiteDatabase.openDatabase(
        dbFile.absolutePath,
        null,
        SQLiteDatabase.OPEN_READONLY
    )

    private var cachedTrackN: Int = -1
    private var cachedTrackInfo: TrackInfo? = null
    private var cachedCues: List<SubtitleCue> = emptyList()

    fun loadAllTrackDurations(): DoubleArray {
        var maxN = 0
        db.rawQuery("SELECT COALESCE(MAX(n), 0) FROM tracks", null).use { c ->
            if (c.moveToFirst()) maxN = c.getInt(0)
        }
        val durations = DoubleArray(maxN + 1)
        db.rawQuery("SELECT n, duration FROM tracks", null).use { c ->
            while (c.moveToNext()) {
                val n = c.getInt(0)
                if (n in 1..maxN) {
                    durations[n] = c.getDouble(1)
                }
            }
        }
        return durations
    }

    @Synchronized
    fun getTrack(n: Int): TrackInfo? {
        if (n <= 0) return null
        if (n == cachedTrackN && cachedTrackInfo != null) return cachedTrackInfo
        loadTrackAndCues(n)
        return cachedTrackInfo
    }

    @Synchronized
    fun findCue(n: Int, posSec: Double): SubtitleCue? {
        if (n <= 0) return null
        if (n != cachedTrackN) {
            loadTrackAndCues(n)
        }
        val cues = cachedCues
        if (cues.isEmpty()) return null
        // Binary search for last cue with startSec <= posSec
        var lo = 0
        var hi = cues.size - 1
        var candidate = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startSec <= posSec) {
                candidate = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (candidate >= 0) {
            val cue = cues[candidate]
            if (posSec < cue.endSec) return cue
        }
        return null
    }

    private fun loadTrackAndCues(n: Int) {
        var info: TrackInfo? = null
        db.rawQuery(
            "SELECT n, id, title, duration, station_zh, station_en, category FROM tracks WHERE n=?",
            arrayOf(n.toString())
        ).use { c ->
            if (c.moveToFirst()) {
                info = TrackInfo(
                    n = c.getInt(0),
                    id = c.getString(1) ?: "",
                    title = c.getString(2) ?: "",
                    duration = c.getDouble(3),
                    stationZh = c.getString(4) ?: "",
                    stationEn = c.getString(5) ?: "",
                    category = c.getString(6) ?: ""
                )
            }
        }
        val list = ArrayList<SubtitleCue>(64)
        db.rawQuery(
            "SELECT a, b, src, zh, speaker FROM cue WHERE n=? ORDER BY a",
            arrayOf(n.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    SubtitleCue(
                        startSec = c.getDouble(0),
                        endSec = c.getDouble(1),
                        srcText = c.getString(2) ?: "",
                        zhText = c.getString(3) ?: "",
                        speaker = c.getString(4) ?: ""
                    )
                )
            }
        }
        cachedTrackN = n
        cachedTrackInfo = info
        cachedCues = list
    }

    override fun close() {
        db.close()
    }
}
