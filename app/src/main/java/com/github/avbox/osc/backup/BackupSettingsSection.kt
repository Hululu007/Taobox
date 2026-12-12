package com.github.avbox.osc.backup

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.github.avbox.osc.ui.components.SettingsCard
import com.github.avbox.osc.ui.components.SettingsCardPosition
import com.github.avbox.osc.ui.components.SettingsGroup
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun BackupSettingsSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var webdavEnabled by remember { mutableStateOf(WebDavBackup.enabled) }
    var webdavUrl by remember { mutableStateOf(WebDavBackup.url) }
    var webdavUser by remember { mutableStateOf(WebDavBackup.user) }
    var webdavPass by remember { mutableStateOf(WebDavBackup.pass) }
    var webdavPath by remember { mutableStateOf(WebDavBackup.path) }
    var statusText by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var localBackups by remember { mutableStateOf(BackupManager.localBackups(context)) }
    var remoteBackups by remember { mutableStateOf<List<WebDavBackup.RemoteBackup>>(emptyList()) }
    var showUrlDialog by remember { mutableStateOf(false) }
    var showUserDialog by remember { mutableStateOf(false) }
    var showPassDialog by remember { mutableStateOf(false) }
    var showPathDialog by remember { mutableStateOf(false) }

    SettingsGroup(title = "备份与恢复") {
        // 本地备份
        SettingsCard(SettingsCardPosition.FIRST) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("本地备份", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            scope.launch {
                                busy = true; statusText = "正在备份…"
                                runCatching { BackupManager.createBackup(context) }
                                    .onSuccess { f ->
                                        statusText = "备份成功: ${f.name}"
                                        localBackups = BackupManager.localBackups(context)
                                    }
                                    .onFailure { statusText = "备份失败: ${it.message}" }
                                busy = false
                            }
                        },
                        enabled = !busy,
                    ) { Text("立即备份") }
                }
                if (localBackups.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text("本地备份 (${localBackups.size})", style = MaterialTheme.typography.bodySmall)
                    localBackups.take(5).forEach { file ->
                        val date = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(file.lastModified()))
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("$date (${file.length() / 1024}KB)", style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                scope.launch {
                                    busy = true; statusText = "正在恢复…"
                                    runCatching { BackupManager.restoreBackup(context, file) }
                                        .onSuccess { r -> statusText = "恢复完成: KV${r.kvCount} 历史${r.recordCount} 收藏${r.collectCount} 追剧${r.followCount}" }
                                        .onFailure { statusText = "恢复失败: ${it.message}" }
                                    busy = false
                                }
                            }) { Text("恢复") }
                        }
                    }
                }
            }
        }

        // WebDAV 配置
        SettingsCard(SettingsCardPosition.MIDDLE) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("WebDAV 云备份", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Switch(checked = webdavEnabled, onCheckedChange = {
                        webdavEnabled = it; WebDavBackup.enabled = it
                    })
                }
                Spacer(Modifier.height(4.dp))
                var dailyOnly by remember { mutableStateOf(com.github.avbox.osc.backup.BackupManager.dailyOnly) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("仅每天备份一次", style = MaterialTheme.typography.bodyMedium)
                        Text("关闭则每次退出都备份", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = dailyOnly, onCheckedChange = {
                        dailyOnly = it; com.github.avbox.osc.backup.BackupManager.dailyOnly = it
                    })
                }
                Spacer(Modifier.height(4.dp))
                var skipExisting by remember { mutableStateOf(com.github.avbox.osc.backup.BackupManager.skipExisting) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("同天已有备份则跳过", style = MaterialTheme.typography.bodyMedium)
                        Text("关闭则每次都上传覆盖", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = skipExisting, onCheckedChange = {
                        skipExisting = it; com.github.avbox.osc.backup.BackupManager.skipExisting = it
                    })
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = webdavUrl, onValueChange = {}, label = { Text("服务器地址") }, readOnly = true,
                    modifier = Modifier.fillMaxWidth(),
                    trailingIcon = { TextButton(onClick = { showUrlDialog = true }) { Text("编辑") } })
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(value = webdavUser, onValueChange = {}, label = { Text("用户名") }, readOnly = true,
                    modifier = Modifier.fillMaxWidth(),
                    trailingIcon = { TextButton(onClick = { showUserDialog = true }) { Text("编辑") } })
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(value = if (webdavPass.isNotEmpty()) "••••••" else "", onValueChange = {}, label = { Text("密码/应用授权码") }, readOnly = true,
                    modifier = Modifier.fillMaxWidth(),
                    trailingIcon = { TextButton(onClick = { showPassDialog = true }) { Text("编辑") } })
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(value = webdavPath, onValueChange = {}, label = { Text("远程目录") }, readOnly = true,
                    modifier = Modifier.fillMaxWidth(),
                    trailingIcon = { TextButton(onClick = { showPathDialog = true }) { Text("编辑") } })
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        scope.launch {
                            busy = true; statusText = "正在上传…"
                            runCatching {
                                val f = BackupManager.createBackup(context)
                                WebDavBackup.upload(context, f)
                            }.onSuccess { name ->
                                statusText = "上传成功: $name"
                                localBackups = BackupManager.localBackups(context)
                            }.onFailure { statusText = "上传失败: ${it.message}" }
                            busy = false
                        }
                    }, enabled = !busy && WebDavBackup.isConfigured()) { Text("立即上传") }
                    OutlinedButton(onClick = {
                        scope.launch {
                            busy = true; statusText = "正在获取云端列表…"
                            WebDavBackup.listRemote()
                                .onSuccess { remoteBackups = it; statusText = "云端 ${it.size} 个备份" }
                                .onFailure { statusText = "获取失败: ${it.message}" }
                            busy = false
                        }
                    }, enabled = !busy && WebDavBackup.isConfigured()) { Text("刷新云端") }
                }
                if (remoteBackups.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text("云端备份 (${remoteBackups.size})", style = MaterialTheme.typography.bodySmall)
                    remoteBackups.take(10).forEach { rb ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(rb.name.removePrefix("taobox_").removeSuffix(".zip"), style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                scope.launch {
                                    busy = true; statusText = "正在下载并恢复…"
                                    runCatching {
                                        val tmp = WebDavBackup.download(rb, context).getOrThrow()
                                        BackupManager.restoreBackup(context, tmp)
                                    }.onSuccess { r -> statusText = "恢复完成: KV${r.kvCount} 历史${r.recordCount} 收藏${r.collectCount} 追剧${r.followCount}" }
                                        .onFailure { statusText = "恢复失败: ${it.message}" }
                                    busy = false
                                }
                            }) { Text("恢复") }
                        }
                    }
                }
            }
        }

        // 状态栏
        if (statusText.isNotEmpty()) {
            SettingsCard(SettingsCardPosition.LAST) {
                Text(statusText, modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    // 编辑对话框
    if (showUrlDialog) EditTextDialog("WebDAV 服务器地址", webdavUrl, { showUrlDialog = false }) {
        webdavUrl = it; WebDavBackup.url = it; showUrlDialog = false
    }
    if (showUserDialog) EditTextDialog("WebDAV 用户名", webdavUser, { showUserDialog = false }) {
        webdavUser = it; WebDavBackup.user = it; showUserDialog = false
    }
    if (showPassDialog) EditTextDialog("WebDAV 密码/应用授权码", webdavPass, { showPassDialog = false }) {
        webdavPass = it; WebDavBackup.pass = it; showPassDialog = false
    }
    if (showPathDialog) EditTextDialog("远程目录", webdavPath, { showPathDialog = false }) {
        webdavPath = it; WebDavBackup.path = it; showPathDialog = false
    }
}

@Composable
private fun EditTextDialog(title: String, initial: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value = text, onValueChange = { text = it }, modifier = Modifier.fillMaxWidth()) },
        confirmButton = { TextButton(onClick = { onConfirm(text.trim()) }) { Text("确定") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
