package com.gtaviradio.subtitles.data

import android.database.sqlite.SQLiteDatabase
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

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

    private val hasCanonSchema: Boolean = runCatching {
        db.rawQuery("SELECT 1 FROM pragma_table_info('tracks') WHERE name='canon_id'", null).use { c ->
            c.moveToFirst()
        }
    }.getOrDefault(false)

    private var cachedTrackN: Int = -1
    private var cachedTrackInfo: TrackInfo? = null
    private var cachedCues: List<SubtitleCue> = emptyList()

    fun loadAllTrackDurations(): DoubleArray {
        val dbLen = dbFileSize()
        val cacheFile = File(dbPath.parentFile, "durations.cache.bin")
        readDurationCache(cacheFile, dbLen)?.let { return it }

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
        if (maxN > 5000) {
            writeDurationCache(cacheFile, dbLen, durations)
        }
        return durations
    }

    private val dbPath: File = dbFile

    private fun dbFileSize(): Long = dbPath.length()

    private fun readDurationCache(cacheFile: File, expectedDbLen: Long): DoubleArray? {
        if (!cacheFile.exists() || cacheFile.length() < 24L) return null
        return runCatching {
            cacheFile.inputStream().buffered().use { ins ->
                val dis = DataInputStream(ins)
                val magic = dis.readInt()
                val dbLen = dis.readLong()
                val count = dis.readInt()
                if (magic != 0x47534455 || dbLen != expectedDbLen || count <= 0 || count > 2_000_000) {
                    return null
                }
                val bytes = ByteArray(count * 8)
                dis.readFully(bytes)
                val out = DoubleArray(count)
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asDoubleBuffer().get(out)
                out
            }
        }.getOrNull()
    }

    private fun writeDurationCache(cacheFile: File, dbLen: Long, durations: DoubleArray) {
        runCatching {
            val tmp = File(cacheFile.parentFile, cacheFile.name + ".tmp")
            tmp.outputStream().buffered().use { out ->
                val dos = DataOutputStream(out)
                dos.writeInt(0x47534455)
                dos.writeLong(dbLen)
                dos.writeInt(durations.size)
                val bb = ByteBuffer.allocate(durations.size * 8).order(ByteOrder.LITTLE_ENDIAN)
                bb.asDoubleBuffer().put(durations)
                out.write(bb.array())
            }
            if (cacheFile.exists()) cacheFile.delete()
            tmp.renameTo(cacheFile)
        }
    }

    @Synchronized
    fun getTrack(n: Int): TrackInfo? {
        if (n <= 0) return null
        if (n == cachedTrackN && cachedTrackInfo != null) return cachedTrackInfo
        loadTrackAndCues(n)
        return cachedTrackInfo
    }

    @Synchronized
    fun getTrackCues(n: Int): List<SubtitleCue> {
        if (n <= 0) return emptyList()
        if (n != cachedTrackN) {
            loadTrackAndCues(n)
        }
        return cachedCues
    }

    fun findActiveCueIndex(cues: List<SubtitleCue>, posSec: Double): Int {
        if (cues.isEmpty()) return -1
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
        return candidate
    }

    @Synchronized
    fun findCue(n: Int, posSec: Double): SubtitleCue? {
        val cues = getTrackCues(n)
        val idx = findActiveCueIndex(cues, posSec)
        if (idx >= 0 && posSec < cues[idx].endSec) return cues[idx]
        return null
    }

    private fun loadTrackAndCues(n: Int) {
        var info: TrackInfo? = null
        val list = ArrayList<SubtitleCue>(64)

        if (hasCanonSchema) {
            var canonId = -1
            db.rawQuery("SELECT duration, canon_id FROM tracks WHERE n=?", arrayOf(n.toString())).use { c ->
                if (c.moveToFirst()) {
                    val dur = c.getDouble(0)
                    canonId = c.getInt(1)
                    info = TrackInfo(
                        n = n,
                        id = "police_$n",
                        title = "警用电台",
                        duration = dur,
                        stationZh = "警用电台",
                        stationEn = "Police Dispatch",
                        category = "police"
                    )
                }
            }
            if (canonId > 0) {
                db.rawQuery(
                    "SELECT a, b, src, zh, speaker FROM cue WHERE canon_id=? ORDER BY a",
                    arrayOf(canonId.toString())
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
            }
        } else {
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
        }
        cachedTrackN = n
        cachedTrackInfo = info
        cachedCues = list
    }

    override fun close() {
        db.close()
    }
}
