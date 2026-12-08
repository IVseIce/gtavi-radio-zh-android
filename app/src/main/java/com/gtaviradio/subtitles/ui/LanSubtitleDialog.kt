package com.gtaviradio.subtitles.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.gtaviradio.subtitles.network.LanSubtitleSender
import kotlinx.coroutines.launch
import java.net.InetAddress

@Composable
fun LanSubtitleDialog(
    initialAddress: String?,
    sendTest: suspend (InetAddress) -> Boolean,
    onSave: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    var address by remember { mutableStateOf(initialAddress.orEmpty()) }
    var result by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val target = LanSubtitleSender.parseAddress(address)
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("局域网字幕输出") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("请先启动接收端，将两台设备连接到同一局域网。")
                OutlinedTextField(
                    value = address,
                    onValueChange = {
                        address = it.take(15)
                        result = ""
                    },
                    label = { Text("接收端 IPv4") },
                    placeholder = { Text("192.168.1.20") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                TextButton(
                    enabled = target != null && !sending,
                    onClick = {
                        val recipient = target ?: return@TextButton
                        sending = true
                        scope.launch {
                            try {
                                result = if (sendTest(recipient)) "测试字幕已发出，请在接收端确认。"
                                else "无法发送，请检查当前网络。"
                            } finally {
                                sending = false
                            }
                        }
                    }
                ) { Text("发送测试") }
                if (result.isNotEmpty()) Text(result)
                if (initialAddress != null) {
                    TextButton(enabled = !sending, onClick = { onSave(null) }) { Text("关闭字幕输出") }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = target != null && !sending,
                onClick = { target?.hostAddress?.let(onSave) }
            ) { Text("保存并开启") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
