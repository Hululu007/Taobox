package com.github.avbox.osc.ui.page

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.github.avbox.osc.download.kernel.DownloadKernel
import kotlinx.coroutines.launch

/**
 * 粘贴直链下载对话框（Ghost 招牌用法）。
 *
 * 统一做三件事，全部走 DownloadKernel 门面：
 *  1. 探测：统一探测链路（HEAD → GET Range → 采样估算 → 清单解析 → Python协议）
 *     → 给出文件大小、是否支持断点、协议、时长
 *  2. 测速：统一测速（取前 8MB 算速）→ 给出速度与是否支持 Range
 *  3. 下载：入队走 Ghost 内核（动态拆分 + 自动加速 + .ghd 断点）
 */
@Composable
fun PasteDownloadDialog(
    onDismiss: () -> Unit,
    onConfirm: (url: String, headers: Map<String, String>) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf("") }
    var ua by remember { mutableStateOf("") }
    var ref by remember { mutableStateOf("") }
    var probing by remember { mutableStateOf(false) }
    var probingSpeed by remember { mutableStateOf(false) }
    var probeText by remember { mutableStateOf("") }
    var sizeText by remember { mutableStateOf("") }
    var speedText by remember { mutableStateOf("") }
    var rangeText by remember { mutableStateOf("") }

    fun buildHeaders(): Map<String, String> = buildMap {
        if (ua.isNotBlank()) put("User-Agent", ua.trim())
        if (ref.isNotBlank()) put("Referer", ref.trim())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("粘贴直链下载") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("直链 / 磁力链 / FTP") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = ua,
                        onValueChange = { ua = it },
                        label = { Text("UA（可选）") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = ref,
                        onValueChange = { ref = it },
                        label = { Text("Referer") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            if (url.isBlank()) return@OutlinedButton
                            probing = true
                            probeText = ""
                            sizeText = ""
                            rangeText = ""
                            scope.launch {
                                val r = DownloadKernel.probe(url.trim(), buildHeaders())
                                probing = false
                                if (r.ok) {
                                    probeText = "协议 ${r.protocol} · 可下载"
                                    sizeText = if (r.size > 0) formatSize(r.size) else "大小未知"
                                    rangeText = if (r.supportsRange) "支持断点续传" else "不支持断点续传"
                                    if (r.segments > 0) {
                                        probeText += " · ${r.segments} 个分片"
                                        if (r.durationSec > 0) probeText += " · ${formatDuration(r.durationSec)}"
                                    }
                                } else {
                                    probeText = "探测失败：${r.error ?: "未知"}"
                                }
                            }
                        },
                        enabled = !probing && url.isNotBlank(),
                    ) { Text(if (probing) "探测中…" else "探测") }
                    OutlinedButton(
                        onClick = {
                            if (url.isBlank()) return@OutlinedButton
                            probingSpeed = true
                            speedText = ""
                            scope.launch {
                                val s = DownloadKernel.speed(url.trim(), buildHeaders())
                                probingSpeed = false
                                speedText = if (s.ok) {
                                    "速度 ${formatSize(s.bytesPerSec)}/s（采样 ${formatSize(s.sampled)}，${s.elapsedMs}ms）"
                                } else {
                                    "测速失败：${s.error ?: "未知"}"
                                }
                            }
                        },
                        enabled = !probingSpeed && url.isNotBlank(),
                    ) { Text(if (probingSpeed) "测速中…" else "测速") }
                }
                if (probing || probingSpeed) {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (probeText.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(probeText, style = MaterialTheme.typography.bodyMedium)
                }
                if (sizeText.isNotBlank() || rangeText.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        listOf(sizeText, rangeText).filter { it.isNotBlank() }.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (speedText.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        speedText,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(url.trim(), buildHeaders()) },
                enabled = url.isNotBlank(),
            ) { Text("开始下载") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/** 字节格式化。 */
private fun formatSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble() / 1024
    var idx = 0
    while (value >= 1024 && idx < units.size - 1) {
        value /= 1024
        idx++
    }
    return String.format("%.2f %s", value, units[idx])
}

/** 时长格式化。 */
private fun formatDuration(sec: Double): String {
    val s = sec.toLong()
    val h = s / 3600
    val m = (s % 3600) / 60
    val ss = s % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, ss) else String.format("%d:%02d", m, ss)
}
