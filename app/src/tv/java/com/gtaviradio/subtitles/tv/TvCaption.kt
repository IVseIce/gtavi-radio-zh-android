package com.gtaviradio.subtitles.tv

internal data class TvCaption(@JvmField val text: String, @JvmField val source: String = "") {
    companion object {
        fun of(text: String, source: String): TvCaption {
            val main = text.trim()
            val original = source.trim()
            return when {
                main.isEmpty() -> TvCaption(original)
                main == original -> TvCaption(main)
                else -> TvCaption(main, original)
            }
        }
    }
}
