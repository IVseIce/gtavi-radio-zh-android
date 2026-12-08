package com.gtaviradio.subtitles.tv

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import kotlin.math.roundToInt

internal class CaptionRenderer(private val service: AccessibilityService) {
    private val windows = service.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val expire = Runnable { clear() }
    private var view: CaptionView? = null
    private var layout: WindowManager.LayoutParams? = null

    fun show(caption: TvCaption, durationMs: Long? = null) {
        main.removeCallbacks(expire)
        if (caption.text.isBlank()) {
            clear()
            return
        }

        val appearance = CaptionAppearance.read(service)
        val position = appearance.position
        val display = service.resources.displayMetrics
        val bottomLimit = if (position == CaptionAppearance.Position.BOTTOM &&
            appearance.size == CaptionAppearance.Size.LARGE) 0.965f else position.end
        val width = (display.widthPixels * 0.80f).roundToInt()
        val height = (display.heightPixels * (bottomLimit - position.start)).roundToInt()
        val margin = (display.heightPixels * if (position.atTop()) position.start else 1 - bottomLimit).roundToInt()
        val gravity = position.gravity()
        val scale = minOf(display.widthPixels / 1920f, display.heightPixels / 1080f)
        try {
            val existing = view
            if (existing == null) {
                val window = WindowManager.LayoutParams(
                    width, height, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT
                ).apply {
                    this.gravity = gravity
                    y = margin
                    title = "GTA VI subtitles"
                }
                val subtitle = CaptionView(service)
                windows.addView(subtitle, window)
                view = subtitle
                layout = window
            } else {
                layout?.let { current ->
                    if (current.width != width || current.height != height || current.y != margin ||
                        current.gravity != gravity
                    ) {
                        current.width = width
                        current.height = height
                        current.y = margin
                        current.gravity = gravity
                        windows.updateViewLayout(existing, current)
                    }
                }
            }
            view?.setCaption(caption, appearance, scale)
            durationMs?.let { main.postDelayed(expire, it) }
            Log.d(TAG, "Caption displayed")
        } catch (failure: WindowManager.BadTokenException) {
            Log.w(TAG, "Overlay window unavailable", failure)
            clear()
        } catch (failure: SecurityException) {
            Log.w(TAG, "Overlay window denied", failure)
            clear()
        }
    }

    fun clear() {
        main.removeCallbacks(expire)
        val subtitle = view ?: return
        view = null
        layout = null
        try {
            windows.removeViewImmediate(subtitle)
        } catch (failure: IllegalArgumentException) {
            Log.d(TAG, "Overlay already detached", failure)
        }
        Log.d(TAG, "Caption cleared")
    }

    private companion object {
        const val TAG = "GameSubTvOverlay"
    }
}
