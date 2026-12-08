package com.gtaviradio.subtitles.tv

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.gtaviradio.subtitles.data.PolicePackImporter
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface

class TvSubtitleActivity : ComponentActivity() {
    private lateinit var controls: LinearLayout
    private lateinit var status: TextView
    private lateinit var appearance: TextView
    private var message = ""

    private val requestAudio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) selectMode(TvMode.HDMI)
        else {
            message = "未授予录音权限，无法读取 HDMI 音频。"
            updateStatus()
        }
    }

    private val pickPolicePack = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            message = "正在导入警用电台资源包…"
            updateStatus()
            val result = PolicePackImporter(applicationContext).importFromZip(uri) {}
            message = if (result.isSuccess) {
                "警用电台已导入，下次进入 HDMI 2 时会自动加载。"
            } else {
                result.exceptionOrNull()?.message ?: "警用电台资源包导入失败。"
            }
            updateStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(24, 18, 24, 18)
        }
        status = addText()
        addButton("接收手机字幕") { selectMode(TvMode.LAN) }.requestFocus()
        if (RedmiHdmi2.isSupported()) {
            addButton("27U HDMI 2 独立识别") {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    selectMode(TvMode.HDMI)
                } else requestAudio.launch(Manifest.permission.RECORD_AUDIO)
            }
            addButton("导入警用电台 ZIP") {
                try {
                    pickPolicePack.launch(arrayOf("application/zip", "application/octet-stream"))
                } catch (_: ActivityNotFoundException) {
                    message = "此固件没有可用的文件选择器。"
                    updateStatus()
                }
            }
        }
        addButton("关闭字幕") { selectMode(TvMode.OFF) }
        addButton("无障碍设置") { openAccessibilitySettings() }
        appearance = addText()
        addButton("切换字号") {
            CaptionAppearance.changeSize(this)
            updateStatus()
        }
        addButton("切换位置") {
            CaptionAppearance.changePosition(this)
            updateStatus()
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(controls)
        })
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun selectMode(mode: TvMode) {
        TvMode.preferences(this).edit().putString(TvMode.KEY, mode.name).apply()
        message = ""
        updateStatus()
        if (mode != TvMode.OFF && !serviceEnabled()) openAccessibilitySettings()
    }

    private fun updateStatus() {
        val prefs = TvMode.preferences(this)
        val network = localAddresses()
        status.text = buildString {
            appendLine("当前模式  ${TvMode.read(prefs).label}")
            appendLine("本机局域网 IPv4  ${network.ifEmpty { "未连接" }}")
            if (!serviceEnabled()) appendLine("请在无障碍设置中开启「GTA VI 电视字幕」。")
            if (message.isNotEmpty()) append(message)
        }.trimEnd()
        val activeAppearance = CaptionAppearance.read(this)
        appearance.text = "字幕位置  ${activeAppearance.position.label}    字号  ${activeAppearance.size.label}"
    }

    private fun serviceEnabled(): Boolean =
        getSystemService(AccessibilityManager::class.java)
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.resolveInfo.serviceInfo.name == TvSubtitleService::class.java.name }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            message = "此固件没有可用的无障碍设置入口。"
            updateStatus()
        }
    }

    private fun localAddresses(): String = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }
            .distinct()
            .joinToString("  ")
    }.getOrDefault("")

    private fun addText(): TextView = TextView(this).apply {
        gravity = Gravity.CENTER
        textSize = 17f
        controls.addView(this)
    }

    private fun addButton(label: String, action: () -> Unit): Button = Button(this).apply {
        text = label
        setOnClickListener { action() }
        controls.addView(this)
    }
}
