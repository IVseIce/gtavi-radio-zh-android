package com.gtaviradio.subtitles.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gtaviradio.subtitles.audio.EngineState
import com.gtaviradio.subtitles.audio.SubtitleUiState
import com.gtaviradio.subtitles.data.LanguageMode
import com.gtaviradio.subtitles.data.SubtitleSettings

@Composable
fun SubtitleScreen(
    uiState: SubtitleUiState,
    settings: SubtitleSettings,
    hasMicPermission: Boolean,
    onRequestMicPermission: () -> Unit,
    onOpenSettings: () -> Unit
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF07090D))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {}
            )
    ) {
        val screenHeight = maxHeight

        // Top-left status pill + top-right settings button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp)
                .align(Alignment.TopCenter),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (settings.showStatusPill) {
                StatusPill(uiState = uiState)
            } else {
                Spacer(Modifier.width(1.dp))
            }

            IconButton(
                onClick = onOpenSettings,
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.08f))
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "字幕设置",
                    tint = Color.White.copy(alpha = 0.78f)
                )
            }
        }

        // Permission prompt if microphone is not yet granted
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
        }

        // Positioned subtitle overlay
        val showZh = settings.languageMode == LanguageMode.BILINGUAL || settings.languageMode == LanguageMode.ZH_ONLY
        val showEn = settings.languageMode == LanguageMode.BILINGUAL || settings.languageMode == LanguageMode.EN_ONLY
        val zhLine = if (showZh) uiState.zhText else ""
        val enLine = if (showEn) uiState.srcText else ""
        val hasSubtitle = zhLine.isNotBlank() || enLine.isNotBlank()

        val topOffset = (screenHeight * settings.verticalPosition).coerceIn(48.dp, screenHeight - 64.dp)

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = topOffset - 60.dp, start = settings.horizontalMarginDp.dp, end = settings.horizontalMarginDp.dp),
            contentAlignment = Alignment.Center
        ) {
            AnimatedVisibility(
                visible = hasSubtitle,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                val textColor = Color(settings.textColorArgb)
                val shadow = if (settings.strokeEnabled) {
                    Shadow(color = Color.Black, offset = Offset(2f, 2f), blurRadius = 6f)
                } else null

                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Black.copy(alpha = settings.bgOpacity))
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (uiState.speaker.isNotBlank()) {
                        Text(
                            text = uiState.speaker,
                            color = Color(0xFFFF85B3),
                            fontSize = (settings.fontSizeSp * 0.62f).sp,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(2.dp))
                    }
                    if (zhLine.isNotBlank()) {
                        Text(
                            text = zhLine,
                            style = TextStyle(
                                color = textColor,
                                fontSize = settings.fontSizeSp.sp,
                                fontWeight = FontWeight.SemiBold,
                                shadow = shadow,
                                lineHeight = (settings.fontSizeSp * 1.28f).sp
                            ),
                            textAlign = TextAlign.Center
                        )
                    }
                    if (enLine.isNotBlank()) {
                        if (zhLine.isNotBlank()) Spacer(Modifier.height(4.dp))
                        Text(
                            text = enLine,
                            style = TextStyle(
                                color = textColor.copy(alpha = if (zhLine.isNotBlank()) 0.82f else 1.0f),
                                fontSize = (if (zhLine.isNotBlank()) settings.fontSizeSp * 0.72f else settings.fontSizeSp).sp,
                                fontWeight = FontWeight.Normal,
                                shadow = shadow,
                                lineHeight = (settings.fontSizeSp * 0.95f).sp
                            ),
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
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
            .background(Color.White.copy(alpha = 0.08f))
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
                    text = "${uiState.matchMs.toInt()}ms",
                    color = Color.White.copy(alpha = 0.45f),
                    fontSize = 11.sp
                )
            }
        }
    }
}
