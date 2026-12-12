package com.github.avbox.osc.backup

import androidx.compose.foundation.layout.*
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
    var progressPercent by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var localBackups by remember { mutableStateOf(BackupManager.localBackups(context)) }
    var remoteBackups by remember { mutableStateOf<List<WebDavBackup.RemoteBackup>>(emptyList()) }
    var showUrlDialog by remember { mutableStateOf(false) }
    var showUserDialog by remember { mutableStateOf(false) }
    var showPassDialog by remember { mutableStateOf(false) }
    var showPathDialog by remember { mutableStateOf(false) }
    var dailyOnly by remember { mutableStateOf(BackupManager.dailyOnly) }
    var skipExisting by remember { mutableStateOf(BackupManager.skipExisting) }
    var onlyLatest by remember { mutableStateOf(BackupManager.onlyLatest) }
    var selectedModules by remember { mutableStateOf(BackupManager.selectedModules()) }
    var authChecked by remember { mutableStateOf(false) }

    val progressCb = BackupManager.ProgressCallback { percent, msg ->
        progressPercent = percent; statusText = msg
    }

    SettingsGroup(title = "备份与恢复") {
        // 模块化选择
        SettingsCard(SettingsCardPosition.FIRST) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("备份内容", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                BackupManager.Module.entries.forEach { module ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Checkbox(
                            checked = module.id in selectedModules,
                            onCheckedChange = { checked ->
                                selectedModules = if (checked) selectedModules + module.id else selectedModules - module.id
                                BackupManager.setSelectedModules(selectedModules)
                            },
                        )
                        Text(module.label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }

        // 本地备份
        SettingsCard(SettingsCardPosition.MIDDLE) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("本地备份", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                var ol by remember { mutableStateOf(onlyLatest) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("仅保留最新一份", style = MaterialTheme.typography.bodyMedium)
                        Text("关闭则按时间戳保留多份(最多10份)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = ol, onCheckedChange = { ol = it; onlyLatest = it; BackupManager.onlyLatest = it })
                }
                Spacer(Modifier.height(8.dp))
                Button(onClick = {
                    scope.launch {
                        busy = true; progressPercent = 0; statusText = "正在备份…"
                        runCatching { BackupManager.createBackup(context, progressCb) }
                            .onSuccess { f -> localBackups = BackupManager.localBackups(context) }
                            .onFailure { statusText = "备份失败: ${it.message}" }
                        busy = false
                    }
                }, enabled = !busy) { Text("立即备份") }
                if (busy && progressPercent > 0) {
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(progress = { progressPercent / 100f }, modifier = Modifier.fillMaxWidth())
                }
                if (localBackups.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text("本地备份 (${localBackups.size})", style = MaterialTheme.typography.bodySmall)
                    localBackups.take(5).forEach { file ->
                        val date = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(file.lastModified()))
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("$date (${file.length() / 1024}KB)", style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                scope.launch {
                                    busy = true; progressPercent = 0; statusText = "正在恢复…"
                                    runCatching { BackupManager.restoreBackup(context, file, progressCb) }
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
                    Switch(checked = webdavEnabled, onCheckedChange = { webdavEnabled = it; WebDavBackup.enabled = it })
                }
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("仅每天备份一次", style = MaterialTheme.typography.bodyMedium)
                        Text("关闭则每次退出都备份", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = dailyOnly, onCheckedChange = { dailyOnly = it; BackupManager.dailyOnly = it })
                }
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("同天已有备份则跳过", style = MaterialTheme.typography.bodyMedium)
                        Text("关闭则每次都上传覆盖", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = skipExisting, onCheckedChange = { skipExisting = it; BackupManager.skipExisting = it })
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = webdavUrl, onValueChange = {}, label = { Text("服务器地址") }, readOnly = true, modifier = Modifier.fillMaxWidth(), trailingIcon = { TextButton(onClick = { showUrlDialog = true }) { Text("编辑") } })
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(value = webdavUser, onValueChange = {}, label = { Text("用户名") }, readOnly = true, modifier = Modifier.fillMaxWidth(), trailingIcon = { TextButton(onClick = { showUserDialog = true }) { Text("编辑") } })
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(value = if (webdavPass.isNotEmpty()) "••••••" else "", onValueChange = {}, label = { Text("密码/应用授权码") }, readOnly = true, modifier = Modifier.fillMaxWidth(), trailingIcon = { TextButton(onClick = { showPassDialog = true }) { Text("编辑") } })
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(value = webdavPath, onValueChange = {}, label = { Text("远程目录") }, readOnly = true, modifier = Modifier.fillMaxWidth(), trailingIcon = { TextButton(onClick = { showPathDialog = true }) { Text("编辑") } })
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // 认证预检按钮
                    OutlinedButton(onClick = {
                        scope.launch {
                            busy = true; statusText = "验证凭据…"
                            WebDavBackup.checkAuth()
                                .onSuccess { authChecked = true; statusText = "✓ 认证成功" }
                                .onFailure { authChecked = false; statusText = "✗ ${it.message}"; webdavPass = "" }
                            busy = false
                        }
                    }, enabled = !busy && WebDavBackup.isConfigured()) { Text("验证连接") }
                    Button(onClick = {
                        scope.launch {
                            busy = true; progressPercent = 0; statusText = "正在上传…"
                            runCatching {
                                val f = BackupManager.createBackup(context, progressCb)
                                WebDavBackup.upload(context, f).getOrThrow()
                            }.onSuccess { name -> statusText = "上传成功: $name"; localBackups = BackupManager.localBackups(context) }
                                .onFailure { statusText = "上传失败: ${it.message}" }
                            busy = false
                        }
                    }, enabled = !busy && WebDavBackup.isConfigured()) { Text("立即上传") }
                    OutlinedButton(onClick = {
                        scope.launch {
                            busy = true; statusText = "获取云端列表…"
                            WebDavBackup.listRemote()
                                .onSuccess { remoteBackups = it; statusText = "云端 ${it.size} 个备份" }
                                .onFailure { statusText = "获取失败: ${it.message}" }
                            busy = false
                        }
                    }, enabled = !busy && WebDavBackup.isConfigured()) { Text("刷新云端") }
                }
                if (busy && progressPercent > 0) {
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(progress = { progressPercent / 100f }, modifier = Modifier.fillMaxWidth())
                }
                if (remoteBackups.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text("云端备份 (${remoteBackups.size})", style = MaterialTheme.typography.bodySmall)
                    remoteBackups.take(10).forEach { rb ->
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(rb.name.removePrefix("taobox_").removeSuffix(".zip"), style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                scope.launch {
                                    busy = true; progressPercent = 0; statusText = "下载并恢复…"
                                    runCatching {
                                        val tmp = WebDavBackup.download(rb, context).getOrThrow()
                                        BackupManager.restoreBackup(context, tmp, progressCb)
                                    }.onFailure { statusText = "恢复失败: ${it.message}" }
                                    busy = false
                                }
                            }) { Text("恢复") }
                        }
                    }
                }
            }
        }

        if (statusText.isNotEmpty()) {
            SettingsCard(SettingsCardPosition.LAST) {
                Text(statusText, modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    if (showUrlDialog) EditTextDialog("WebDAV 服务器地址", webdavUrl, { showUrlDialog = false }) { webdavUrl = it; WebDavBackup.url = it; showUrlDialog = false }
    if (showUserDialog) EditTextDialog("WebDAV 用户名", webdavUser, { showUserDialog = false }) { webdavUser = it; WebDavBackup.user = it; showUserDialog = false }
    if (showPassDialog) EditTextDialog("WebDAV 密码/应用授权码", webdavPass, { showPassDialog = false }) { webdavPass = it; WebDavBackup.pass = it; showPassDialog = false }
    if (showPathDialog) EditTextDialog("远程目录", webdavPath, { showPathDialog = false }) { webdavPath = it; WebDavBackup.path = it; showPathDialog = false }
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
