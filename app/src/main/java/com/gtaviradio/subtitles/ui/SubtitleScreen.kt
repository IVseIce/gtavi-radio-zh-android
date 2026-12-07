package com.gtaviradio.subtitles.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gtaviradio.subtitles.audio.EngineState
import com.gtaviradio.subtitles.audio.SubtitleUiState
import com.gtaviradio.subtitles.data.LanguageMode
import com.gtaviradio.subtitles.data.SubtitleCue
import com.gtaviradio.subtitles.data.SubtitleSettings
import kotlinx.coroutines.delay
import kotlin.math.abs

@Composable
fun SubtitleScreen(
    uiState: SubtitleUiState,
    settings: SubtitleSettings,
    hasMicPermission: Boolean,
    onRequestMicPermission: () -> Unit,
    onOpenSettings: () -> Unit
) {
    // Auto-fade HUD controls after 3.5s of inactivity for OLED burn-in protection
    var hudVisible by remember { mutableStateOf(true) }
    var interactionTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(interactionTick) {
        hudVisible = true
        delay(3500L)
        hudVisible = false
    }

    var centerStatusVisible by remember { mutableStateOf(true) }
    LaunchedEffect(uiState.engineState, uiState.statusMessage, interactionTick, uiState.cues.isEmpty()) {
        if (uiState.cues.isEmpty()) {
            centerStatusVisible = true
            if (uiState.engineState != EngineState.LOADING && uiState.engineState != EngineState.ERROR) {
                delay(3500L)
                centerStatusVisible = false
            }
        } else {
            centerStatusVisible = false
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black) // Pure OLED black
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.any { it.pressed }) {
                            interactionTick++
                        }
                    }
                }
            }
    ) {
        val screenHeight = maxHeight
        val listState = rememberLazyListState()
        var userTouchedScroll by remember { mutableStateOf(false) }
        var isDragging by remember { mutableStateOf(false) }

        LaunchedEffect(listState.interactionSource) {
            listState.interactionSource.interactions.collect { interaction ->
                when (interaction) {
                    is DragInteraction.Start -> {
                        isDragging = true
                        userTouchedScroll = true
                    }
                    is DragInteraction.Stop, is DragInteraction.Cancel -> {
                        isDragging = false
                    }
                }
            }
        }

        LaunchedEffect(isDragging, listState.isScrollInProgress) {
            if (!isDragging && !listState.isScrollInProgress && userTouchedScroll) {
                // Wait 1 second after finger release & fling settle, then return to current subtitle
                delay(1000L)
                userTouchedScroll = false
                val target = uiState.activeCueIndex.coerceAtLeast(0)
                if (target < uiState.cues.size) {
                    listState.animateScrollToItem(target)
                }
            }
        }

        LaunchedEffect(uiState.trackN, uiState.activeCueIndex) {
            if (!userTouchedScroll && uiState.cues.isNotEmpty()) {
                val target = uiState.activeCueIndex.coerceAtLeast(0)
                if (target < uiState.cues.size) {
                    listState.animateScrollToItem(target)
                }
            }
        }

        // Centered lyrics-style scrolling subtitles
        if (!hasMicPermission) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.Default.Mic,
                    contentDescription = null,
                    tint = Color(0xFFFF4D8D),
                    modifier = Modifier.size(48.dp)
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "需要麦克风权限以实时监听游戏外放音频",
                    color = Color.White,
                    fontSize = 18.sp
                )
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = onRequestMicPermission,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF4D8D))
                ) {
                    Text("授予麦克风权限", color = Color.White)
                }
            }
        } else if (uiState.cues.isNotEmpty()) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = settings.horizontalMarginDp.dp),
                contentPadding = PaddingValues(vertical = screenHeight * 0.40f),
                verticalArrangement = Arrangement.spacedBy(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                itemsIndexed(
                    items = uiState.cues,
                    key = { idx, cue -> "${uiState.libIndex}_${uiState.trackN}_${idx}_${cue.startSec}" }
                ) { index, cue ->
                    val distance = if (uiState.activeCueIndex >= 0) abs(index - uiState.activeCueIndex) else index + 1
                    val isActive = index == uiState.activeCueIndex
                    LyricCueItem(
                        cue = cue,
                        isActive = isActive,
                        distance = distance,
                        settings = settings
                    )
                }
            }
        } else {
            // Subtle centered status when searching / lost; auto-fades to pure OLED black after 3.5s
            AnimatedVisibility(
                visible = centerStatusVisible,
                enter = fadeIn(tween(250)),
                exit = fadeOut(tween(800)),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Text(
                    text = uiState.statusMessage,
                    color = Color.White.copy(alpha = 0.28f),
                    fontSize = 16.sp
                )
            }
        }

        // Auto-fading HUD (status pill + settings button)
        AnimatedVisibility(
            visible = hudVisible || !hasMicPermission,
            enter = fadeIn(tween(250)),
            exit = fadeOut(tween(600)),
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (settings.showStatusPill) {
                    StatusPill(uiState = uiState)
                } else {
                    Spacer(Modifier.width(1.dp))
                }

                IconButton(
                    onClick = {
                        interactionTick++
                        onOpenSettings()
                    },
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.10f))
                ) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = "字幕设置",
                        tint = Color.White.copy(alpha = 0.85f)
                    )
                }
            }
        }
    }
}

@Composable
private fun LyricCueItem(
    cue: SubtitleCue,
    isActive: Boolean,
    distance: Int,
    settings: SubtitleSettings
) {
    val showZh = settings.languageMode == LanguageMode.BILINGUAL || settings.languageMode == LanguageMode.ZH_ONLY
    val showEn = settings.languageMode == LanguageMode.BILINGUAL || settings.languageMode == LanguageMode.EN_ONLY
    val zhLine = if (showZh) cue.zhText else ""
    val enLine = if (showEn) cue.srcText else ""
    if (zhLine.isBlank() && enLine.isBlank()) return

    val targetAlpha = when {
        isActive -> 1.0f
        distance == 1 -> 0.42f
        distance == 2 -> 0.22f
        else -> 0.12f
    }
    val animAlpha by animateFloatAsState(targetValue = targetAlpha, animationSpec = tween(220), label = "cueAlpha")
    val scale = if (isActive) 1.08f else 0.78f
    val baseColor = Color(settings.textColorArgb)
    val shadow = if (isActive && settings.strokeEnabled) {
        Shadow(color = Color.Black, offset = Offset(2f, 2f), blurRadius = 6f)
    } else null

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(animAlpha)
            .clip(RoundedCornerShape(12.dp))
            .background(if (isActive && settings.bgOpacity > 0.01f) Color(0xFF121212).copy(alpha = settings.bgOpacity * 0.5f) else Color.Transparent)
            .padding(horizontal = 20.dp, vertical = if (isActive) 10.dp else 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (isActive && cue.speaker.isNotBlank()) {
            Text(
                text = cue.speaker,
                color = Color(0xFFFF85B3),
                fontSize = (settings.fontSizeSp * 0.58f).sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(2.dp))
        }
        if (zhLine.isNotBlank()) {
            Text(
                text = zhLine,
                style = TextStyle(
                    color = baseColor,
                    fontSize = (settings.fontSizeSp * scale).sp,
                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
                    shadow = shadow,
                    lineHeight = (settings.fontSizeSp * scale * 1.28f).sp
                ),
                textAlign = TextAlign.Center
            )
        }
        if (enLine.isNotBlank()) {
            if (zhLine.isNotBlank()) Spacer(Modifier.height(4.dp))
            Text(
                text = enLine,
                style = TextStyle(
                    color = baseColor.copy(alpha = if (zhLine.isNotBlank()) 0.80f else 1.0f),
                    fontSize = ((if (zhLine.isNotBlank()) settings.fontSizeSp * 0.72f else settings.fontSizeSp) * scale).sp,
                    fontWeight = if (isActive && zhLine.isBlank()) FontWeight.Bold else FontWeight.Normal,
                    shadow = shadow,
                    lineHeight = (settings.fontSizeSp * scale * 0.96f).sp
                ),
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun StatusPill(uiState: SubtitleUiState) {
    val dotColor = when (uiState.engineState) {
        EngineState.LOCKED -> Color(0xFF34D399)
        EngineState.SWITCHING -> Color(0xFFFBBF24)
        EngineState.SEARCHING -> Color(0xFF60A5FA)
        EngineState.LOADING -> Color(0xFFA78BFA)
        EngineState.LOST, EngineState.ERROR -> Color(0xFFF87171)
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Color.White.copy(alpha = 0.10f))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(9.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Spacer(Modifier.width(8.dp))
        if (uiState.activeDomainTag.isNotBlank()) {
            Text(
                text = "[${uiState.activeDomainTag}] ",
                color = Color(0xFFFF85B3),
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Text(
            text = uiState.statusMessage,
            color = Color.White.copy(alpha = 0.88f),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
        if (uiState.isRunning) {
            Spacer(Modifier.width(10.dp))
            val normLevel = ((uiState.levelDb + 75f) / 60f).coerceIn(0f, 1f)
            Box(
                modifier = Modifier
                    .width(36.dp)
                    .height(5.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(Color.White.copy(alpha = 0.14f))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(normLevel)
                        .height(5.dp)
                        .background(dotColor.copy(alpha = 0.85f))
                )
            }
            if (uiState.matchMs > 0f) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (uiState.hardwareSummaryBadge.isNotBlank()) {
                        "${uiState.hardwareSummaryBadge} · ${uiState.matchMs.toInt()}ms"
                    } else {
                        "${uiState.matchMs.toInt()}ms"
                    },
                    color = Color.White.copy(alpha = 0.45f),
                    fontSize = 11.sp
                )
            }
        }
    }
}
