package com.gtaviradio.subtitles

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.gtaviradio.subtitles.audio.RecognitionController
import com.gtaviradio.subtitles.data.PolicePackImporter
import com.gtaviradio.subtitles.data.ResourcePackInfo
import com.gtaviradio.subtitles.data.ResourcePackManager
import com.gtaviradio.subtitles.data.SettingsRepository
import com.gtaviradio.subtitles.data.SubtitleSettings
import com.gtaviradio.subtitles.network.LanSubtitleSender
import com.gtaviradio.subtitles.ui.DebugPanelDialog
import com.gtaviradio.subtitles.ui.LanSubtitleDialog
import com.gtaviradio.subtitles.ui.PoliceImportState
import com.gtaviradio.subtitles.ui.SettingsSheet
import com.gtaviradio.subtitles.ui.SubtitleScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private lateinit var controller: RecognitionController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableImmersiveMode()

        controller = RecognitionController(applicationContext)
        val packManager = ResourcePackManager(applicationContext)
        val policeImporter = PolicePackImporter(applicationContext)
        val settingsRepo = SettingsRepository(applicationContext)
        val lanSender = LanSubtitleSender()

        setContent {
            val scope = rememberCoroutineScope()
            val uiState by controller.uiState.collectAsState()
            val loadedSettings by settingsRepo.settingsFlow.collectAsState(initial = null)
            val settings = loadedSettings ?: SubtitleSettings()
            var packs by remember { mutableStateOf<List<ResourcePackInfo>>(emptyList()) }
            var showSettings by remember { mutableStateOf(false) }
            var showDebugPanel by remember { mutableStateOf(false) }
            var showLanOutput by remember { mutableStateOf(false) }
            var policeImportState by remember { mutableStateOf<PoliceImportState>(PoliceImportState.Idle) }

            val zipPickerLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument()
            ) { uri ->
                if (uri != null) {
                    scope.launch {
                        val res = policeImporter.importFromZip(uri) { progress ->
                            policeImportState = PoliceImportState.Importing(progress)
                        }
                        if (res.isSuccess) {
                            packs = withContext(Dispatchers.IO) { packManager.listInstalledPacks() }
                            settingsRepo.update { it.copy(enablePolice = true) }
                            policeImportState = PoliceImportState.Idle
                        } else {
                            policeImportState = PoliceImportState.Error(
                                res.exceptionOrNull()?.message ?: "导入失败"
                            )
                        }
                    }
                }
            }

            var hasMicPermission by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                )
            }

            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                hasMicPermission = granted
            }

            LaunchedEffect(loadedSettings) {
                loadedSettings?.let { controller.updateSettings(it) }
            }

            LaunchedEffect(settings.lanSubtitleAddress, settings.languageMode, showLanOutput) {
                val destination = LanSubtitleSender.parseAddress(settings.lanSubtitleAddress.orEmpty())
                if (destination == null || showLanOutput) return@LaunchedEffect
                lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    lanSender.forward(destination, settings.languageMode, controller.uiState)
                }
            }

            LaunchedEffect(Unit) {
                withContext(Dispatchers.IO) {
                    packManager.ensureAllDefaultPacksExtracted()
                    packs = packManager.listInstalledPacks()
                }
                if (!hasMicPermission) {
                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }

            LaunchedEffect(
                packs,
                loadedSettings?.enableRadio,
                loadedSettings?.enableMusic,
                loadedSettings?.enableNpc,
                loadedSettings?.enablePolice
            ) {
                val activeSettings = loadedSettings ?: return@LaunchedEffect
                if (packs.isEmpty()) return@LaunchedEffect
                val enabled = packs.filter { p ->
                    when (p.id) {
                        "radio" -> activeSettings.enableRadio
                        "music" -> activeSettings.enableMusic
                        "npc" -> activeSettings.enableNpc
                        "police" -> activeSettings.enablePolice
                        else -> false
                    }
                }
                withContext(Dispatchers.IO) {
                    controller.loadPacks(enabled)
                }
                controller.updateSettings(activeSettings)
                if (hasMicPermission && enabled.isNotEmpty()) {
                    controller.start()
                }
            }

            LaunchedEffect(hasMicPermission, uiState.packName) {
                if (hasMicPermission && uiState.packName.isNotEmpty() && !uiState.isRunning) {
                    controller.start()
                }
            }

            DisposableEffect(Unit) {
                onDispose {
                    controller.release()
                }
            }

            SubtitleScreen(
                uiState = uiState,
                settings = settings,
                hasMicPermission = hasMicPermission,
                onRequestMicPermission = {
                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                },
                onOpenSettings = { showSettings = true }
            )

            if (showSettings) {
                SettingsSheet(
                    settings = settings,
                    packs = packs,
                    policeImportState = policeImportState,
                    hardwareBadge = uiState.hardwareSummaryBadge,
                    onImportPoliceZip = {
                        zipPickerLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                    },
                    onRemovePolicePack = {
                        scope.launch {
                            settingsRepo.update { it.copy(enablePolice = false) }
                            policeImporter.remove()
                            packs = withContext(Dispatchers.IO) { packManager.listInstalledPacks() }
                        }
                    },
                    onOpenDebugPanel = {
                        showSettings = false
                        showDebugPanel = true
                    },
                    onOpenLanOutput = {
                        showSettings = false
                        showLanOutput = true
                    },
                    onUpdate = { transform ->
                        scope.launch { settingsRepo.update(transform) }
                    },
                    onDismiss = { showSettings = false }
                )
            }

            if (showDebugPanel) {
                DebugPanelDialog(
                    onResetProbeCache = { controller.resetAudioProbeCache() },
                    onDismiss = { showDebugPanel = false }
                )
            }

            if (showLanOutput) {
                LanSubtitleDialog(
                    initialAddress = settings.lanSubtitleAddress,
                    sendTest = lanSender::sendTest,
                    onSave = { address ->
                        scope.launch {
                            settingsRepo.update { it.copy(lanSubtitleAddress = address) }
                            showLanOutput = false
                        }
                    },
                    onDismiss = { showLanOutput = false }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::controller.isInitialized) {
            controller.onForegroundResumed()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enableImmersiveMode()
    }

    private fun enableImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}
