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
import com.gtaviradio.subtitles.audio.RecognitionController
import com.gtaviradio.subtitles.data.PolicePackImporter
import com.gtaviradio.subtitles.data.ResourcePackInfo
import com.gtaviradio.subtitles.data.ResourcePackManager
import com.gtaviradio.subtitles.data.SettingsRepository
import com.gtaviradio.subtitles.data.SubtitleSettings
import com.gtaviradio.subtitles.ui.PoliceImportState
import com.gtaviradio.subtitles.ui.SettingsSheet
import com.gtaviradio.subtitles.ui.SubtitleScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val controller = RecognitionController()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableImmersiveMode()

        val packManager = ResourcePackManager(applicationContext)
        val policeImporter = PolicePackImporter(applicationContext)
        val settingsRepo = SettingsRepository(applicationContext)

        setContent {
            val scope = rememberCoroutineScope()
            val uiState by controller.uiState.collectAsState()
            val settings by settingsRepo.settingsFlow.collectAsState(initial = SubtitleSettings())
            var packs by remember { mutableStateOf<List<ResourcePackInfo>>(emptyList()) }
            var showSettings by remember { mutableStateOf(false) }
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

            LaunchedEffect(settings) {
                controller.updateSettings(settings)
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

            LaunchedEffect(packs, settings.enableRadio, settings.enableMusic, settings.enableNpc, settings.enablePolice) {
                if (packs.isEmpty()) return@LaunchedEffect
                val enabled = packs.filter { p ->
                    when (p.id) {
                        "radio" -> settings.enableRadio
                        "music" -> settings.enableMusic
                        "npc" -> settings.enableNpc
                        "police" -> settings.enablePolice
                        else -> false
                    }
                }
                withContext(Dispatchers.IO) {
                    controller.loadPacks(enabled)
                }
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
                    onUpdate = { transform ->
                        scope.launch { settingsRepo.update(transform) }
                    },
                    onDismiss = { showSettings = false }
                )
            }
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
