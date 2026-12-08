package com.gtaviradio.subtitles.tv

import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

internal object RedmiHdmi2 {
    private const val INPUT_SETTING = "current_source_for_tvplayer"
    private const val HDMI_2 = 24

    fun isSupported(): Boolean =
        Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) &&
            Build.DEVICE == "beekeeper" && Build.MODEL == "MiTV-MFFU1" &&
            Build.VERSION.SDK_INT == 34

    fun isSelected(context: Context): Boolean = source(context) == HDMI_2

    fun observeSelection(context: Context) = callbackFlow {
        val resolver = context.contentResolver
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) {
                trySend(isSelected(context))
            }
        }
        resolver.registerContentObserver(Settings.System.getUriFor(INPUT_SETTING), false, observer)
        trySend(isSelected(context))
        awaitClose { resolver.unregisterContentObserver(observer) }
    }.distinctUntilChanged()

    private fun source(context: Context): Int =
        Settings.System.getInt(context.contentResolver, INPUT_SETTING, -1)
}
