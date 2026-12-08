package com.gtaviradio.subtitles.tv

import android.content.Context
import android.content.SharedPreferences

internal enum class TvMode(val label: String) {
    OFF("已关闭"),
    LAN("接收手机字幕"),
    HDMI("27U HDMI 2 独立识别");

    companion object {
        const val KEY = "mode"

        fun preferences(context: Context): SharedPreferences =
            context.getSharedPreferences("tv_subtitles", Context.MODE_PRIVATE)

        fun read(prefs: SharedPreferences): TvMode =
            values().firstOrNull { it.name == prefs.getString(KEY, null) } ?: OFF
    }
}
