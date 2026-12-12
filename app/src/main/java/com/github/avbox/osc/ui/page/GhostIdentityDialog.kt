package com.github.avbox.osc.ui.page

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.github.avbox.osc.download.kernel.GhostIdentity

/**
 * 下载身份预设编辑对话框。
 *
 * 移植自 Ghost-Downloader-3 的 identityPresets（app/client.py 的 matchIdentityPreset）：
 * 按 host 匹配规则，命中则用该规则指定的 UA 与附加请求头。
 * 不同源的 CDN 要求不一样（有的必须带 Referer，有的必须移动端 UA），
 * 这是"有的源能下有的不能"的根因，做成可配置最直接。
 */
@Composable
fun GhostIdentityDialog(
    onDismiss: () -> Unit,
    onSave: (List<GhostIdentity.Preset>) -> Unit,
) {
    var list by remember { mutableStateOf(GhostIdentity.presets()) }
    var editing by remember { mutableStateOf<GhostIdentity.Preset?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("下载身份预设") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    "按站点域名匹配，命中后用指定的 UA 和附加请求头下载。支持 *.example.com 通配。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                LazyColumn(
                    modifier = Modifier.heightIn(max = 260.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(list) { preset ->
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            preset.hosts.joinToString(", "),
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                        preset.ua?.let {
                                            Text(
                                                "UA: ${it.take(48)}${if (it.length > 48) "…" else ""}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        if (preset.headers.isNotEmpty()) {
                                            Text(
                                                "头: ${preset.headers.keys.joinToString(", ")}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    TextButton(onClick = { editing = preset }) { Text("改") }
                                    TextButton(onClick = { list = list - preset }) { Text("删") }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = {
                        editing = GhostIdentity.Preset(
                            enabled = true,
                            hosts = listOf(""),
                            ua = "",
                            headers = emptyMap(),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("新增预设") }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(list); onDismiss() }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )

    editing?.let { target ->
        var hosts by remember(target) { mutableStateOf(target.hosts.joinToString(", ")) }
        var ua by remember(target) { mutableStateOf(target.ua ?: "") }
        var referer by remember(target) { mutableStateOf(target.headers["Referer"] ?: "") }
        var origin by remember(target) { mutableStateOf(target.headers["Origin"] ?: "") }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("编辑预设") },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = hosts,
                        onValueChange = { hosts = it },
                        label = { Text("域名（逗号分隔，支持 *.x.com）") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = ua,
                        onValueChange = { ua = it },
                        label = { Text("User-Agent（留空则用源站 UA）") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = referer,
                        onValueChange = { referer = it },
                        label = { Text("Referer（可选）") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = origin,
                        onValueChange = { origin = it },
                        label = { Text("Origin（可选）") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val newPreset = GhostIdentity.Preset(
                        enabled = true,
                        hosts = hosts.split(',').map { it.trim() }.filter { it.isNotBlank() },
                        ua = ua.trim().takeIf { it.isNotBlank() },
                        headers = buildMap {
                            referer.trim().takeIf { it.isNotBlank() }?.let { put("Referer", it) }
                            origin.trim().takeIf { it.isNotBlank() }?.let { put("Origin", it) }
                        },
                    )
                    list = if (list.contains(target)) {
                        list.map { if (it == target) newPreset else it }
                    } else {
                        list + newPreset
                    }
                    editing = null
                }) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { editing = null }) { Text("取消") }
            },
        )
    }
}
