package com.gtaviradio.subtitles.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "subtitle_settings")

enum class LanguageMode(val label: String) {
    BILINGUAL("中英双语"),
    ZH_ONLY("仅中文"),
    EN_ONLY("仅原文")
}

enum class SensitivityLevel(val code: Int, val label: String) {
    STANDARD(0, "标准省电"),
    BALANCED(1, "增强均衡"),
    EXTREME(2, "极限高敏")
}

enum class MicPolicyOption(val code: Int, val label: String) {
    AUTO_ADAPTIVE(0, "自动全兼容多麦阵列"),
    TOP_OR_BACK_ONLY(1, "仅顶/背部麦"),
    BOTTOM_ONLY(2, "仅底部主麦"),
    SAFE_MONO(3, "安全兼容单麦")
}

data class SubtitleSettings(
    val languageMode: LanguageMode = LanguageMode.BILINGUAL,
    val fontSizeSp: Float = 28f,
    val textColorArgb: Long = 0xFFFFFFFFL,
    val strokeEnabled: Boolean = true,
    val bgOpacity: Float = 0.55f,
    val verticalPosition: Float = 0.85f,
    val horizontalMarginDp: Float = 48f,
    val syncOffsetMs: Int = 0,
    val silenceDb: Float = -70f,
    val micGain: Float = 2.5f,
    val showStatusPill: Boolean = true,
    val enableRadio: Boolean = true,
    val enableMusic: Boolean = true,
    val enableNpc: Boolean = true,
    val enablePolice: Boolean = false,
    val sensitivityLevel: SensitivityLevel = SensitivityLevel.EXTREME,
    val micPolicy: MicPolicyOption = MicPolicyOption.AUTO_ADAPTIVE,
    val lanSubtitleAddress: String? = null
)

class SettingsRepository(private val context: Context) {
    private object Keys {
        val LANGUAGE_MODE = stringPreferencesKey("language_mode")
        val FONT_SIZE_SP = floatPreferencesKey("font_size_sp")
        val TEXT_COLOR = longPreferencesKey("text_color")
        val STROKE_ENABLED = booleanPreferencesKey("stroke_enabled")
        val BG_OPACITY = floatPreferencesKey("bg_opacity")
        val VERTICAL_POS = floatPreferencesKey("vertical_pos")
        val HORIZONTAL_MARGIN = floatPreferencesKey("horizontal_margin")
        val SYNC_OFFSET_MS = intPreferencesKey("sync_offset_ms")
        val SILENCE_DB = floatPreferencesKey("silence_db")
        val MIC_GAIN = floatPreferencesKey("mic_gain")
        val SHOW_STATUS_PILL = booleanPreferencesKey("show_status_pill")
        val ENABLE_RADIO = booleanPreferencesKey("enable_radio")
        val ENABLE_MUSIC = booleanPreferencesKey("enable_music")
        val ENABLE_NPC = booleanPreferencesKey("enable_npc")
        val ENABLE_POLICE = booleanPreferencesKey("enable_police")
        val SENSITIVITY_LEVEL = stringPreferencesKey("sensitivity_level")
        val MIC_POLICY = stringPreferencesKey("mic_policy")
        val LAN_SUBTITLE_ADDRESS = stringPreferencesKey("lan_subtitle_address")
    }

    val settingsFlow: Flow<SubtitleSettings> = context.dataStore.data.map { p ->
        val modeName = p[Keys.LANGUAGE_MODE] ?: LanguageMode.BILINGUAL.name
        val mode = runCatching { LanguageMode.valueOf(modeName) }.getOrDefault(LanguageMode.BILINGUAL)
        val sens = runCatching {
            SensitivityLevel.valueOf(p[Keys.SENSITIVITY_LEVEL] ?: SensitivityLevel.EXTREME.name)
        }.getOrDefault(SensitivityLevel.EXTREME)
        val micPol = runCatching {
            MicPolicyOption.valueOf(p[Keys.MIC_POLICY] ?: MicPolicyOption.AUTO_ADAPTIVE.name)
        }.getOrDefault(MicPolicyOption.AUTO_ADAPTIVE)
        SubtitleSettings(
            languageMode = mode,
            fontSizeSp = p[Keys.FONT_SIZE_SP] ?: 28f,
            textColorArgb = p[Keys.TEXT_COLOR] ?: 0xFFFFFFFFL,
            strokeEnabled = p[Keys.STROKE_ENABLED] ?: true,
            bgOpacity = p[Keys.BG_OPACITY] ?: 0.55f,
            verticalPosition = p[Keys.VERTICAL_POS] ?: 0.85f,
            horizontalMarginDp = p[Keys.HORIZONTAL_MARGIN] ?: 48f,
            syncOffsetMs = p[Keys.SYNC_OFFSET_MS] ?: 0,
            silenceDb = p[Keys.SILENCE_DB] ?: -70f,
            micGain = p[Keys.MIC_GAIN] ?: 2.5f,
            showStatusPill = p[Keys.SHOW_STATUS_PILL] ?: true,
            enableRadio = p[Keys.ENABLE_RADIO] ?: true,
            enableMusic = p[Keys.ENABLE_MUSIC] ?: true,
            enableNpc = p[Keys.ENABLE_NPC] ?: true,
            enablePolice = p[Keys.ENABLE_POLICE] ?: false,
            sensitivityLevel = sens,
            micPolicy = micPol,
            lanSubtitleAddress = p[Keys.LAN_SUBTITLE_ADDRESS]
        )
    }

    suspend fun update(transform: (SubtitleSettings) -> SubtitleSettings) {
        context.dataStore.edit { p ->
            val current = SubtitleSettings(
                languageMode = runCatching {
                    LanguageMode.valueOf(p[Keys.LANGUAGE_MODE] ?: LanguageMode.BILINGUAL.name)
                }.getOrDefault(LanguageMode.BILINGUAL),
                fontSizeSp = p[Keys.FONT_SIZE_SP] ?: 28f,
                textColorArgb = p[Keys.TEXT_COLOR] ?: 0xFFFFFFFFL,
                strokeEnabled = p[Keys.STROKE_ENABLED] ?: true,
                bgOpacity = p[Keys.BG_OPACITY] ?: 0.55f,
                verticalPosition = p[Keys.VERTICAL_POS] ?: 0.85f,
                horizontalMarginDp = p[Keys.HORIZONTAL_MARGIN] ?: 48f,
                syncOffsetMs = p[Keys.SYNC_OFFSET_MS] ?: 0,
                silenceDb = p[Keys.SILENCE_DB] ?: -70f,
                micGain = p[Keys.MIC_GAIN] ?: 2.5f,
                showStatusPill = p[Keys.SHOW_STATUS_PILL] ?: true,
                enableRadio = p[Keys.ENABLE_RADIO] ?: true,
                enableMusic = p[Keys.ENABLE_MUSIC] ?: true,
                enableNpc = p[Keys.ENABLE_NPC] ?: true,
                enablePolice = p[Keys.ENABLE_POLICE] ?: false,
                sensitivityLevel = runCatching {
                    SensitivityLevel.valueOf(p[Keys.SENSITIVITY_LEVEL] ?: SensitivityLevel.EXTREME.name)
                }.getOrDefault(SensitivityLevel.EXTREME),
                micPolicy = runCatching {
                    MicPolicyOption.valueOf(p[Keys.MIC_POLICY] ?: MicPolicyOption.AUTO_ADAPTIVE.name)
                }.getOrDefault(MicPolicyOption.AUTO_ADAPTIVE),
                lanSubtitleAddress = p[Keys.LAN_SUBTITLE_ADDRESS]
            )
            val next = transform(current)
            p[Keys.LANGUAGE_MODE] = next.languageMode.name
            p[Keys.FONT_SIZE_SP] = next.fontSizeSp
            p[Keys.TEXT_COLOR] = next.textColorArgb
            p[Keys.STROKE_ENABLED] = next.strokeEnabled
            p[Keys.BG_OPACITY] = next.bgOpacity
            p[Keys.VERTICAL_POS] = next.verticalPosition
            p[Keys.HORIZONTAL_MARGIN] = next.horizontalMarginDp
            p[Keys.SYNC_OFFSET_MS] = next.syncOffsetMs
            p[Keys.SILENCE_DB] = next.silenceDb
            p[Keys.MIC_GAIN] = next.micGain
            p[Keys.SHOW_STATUS_PILL] = next.showStatusPill
            p[Keys.ENABLE_RADIO] = next.enableRadio
            p[Keys.ENABLE_MUSIC] = next.enableMusic
            p[Keys.ENABLE_NPC] = next.enableNpc
            p[Keys.ENABLE_POLICE] = next.enablePolice
            p[Keys.SENSITIVITY_LEVEL] = next.sensitivityLevel.name
            p[Keys.MIC_POLICY] = next.micPolicy.name
            val lanAddress = next.lanSubtitleAddress
            if (lanAddress == null) p.remove(Keys.LAN_SUBTITLE_ADDRESS)
            else p[Keys.LAN_SUBTITLE_ADDRESS] = lanAddress
        }
    }
}
