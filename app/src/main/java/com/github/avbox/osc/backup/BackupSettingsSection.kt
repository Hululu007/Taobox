package com.github.avbox.osc.backup

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import java.io.File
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

    // 实时探测本地备份文件存在性，文件被外部删除后自动从列表移除
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(2000)
            val current = BackupManager.localBackups(context)
            if (current.map { it.absolutePath } != localBackups.map { it.absolutePath }) {
                localBackups = current
            }
        }
    }
    var remoteBackups by remember { mutableStateOf<List<WebDavBackup.RemoteBackup>>(emptyList()) }
    var showUrlDialog by remember { mutableStateOf(false) }
    var showUserDialog by remember { mutableStateOf(false) }
    var showPassDialog by remember { mutableStateOf(false) }
    var showPathDialog by remember { mutableStateOf(false) }
    var dailyOnly by remember { mutableStateOf(BackupManager.dailyOnly) }
    var skipExisting by remember { mutableStateOf(BackupManager.skipExisting) }
    var onlyLatest by remember { mutableStateOf(BackupManager.onlyLatest) }
    var selectedModules by remember { mutableStateOf(BackupManager.selectedModules()) }
    var customBackupDir by remember { mutableStateOf(BackupManager.customBackupDir) }

    // SAF 目录选择器
    val dirPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            customBackupDir = uri.toString()
            BackupManager.customBackupDir = uri.toString()
        }
    }

    val progressCb = BackupManager.ProgressCallback { percent, msg ->
        progressPercent = percent; statusText = msg
    }

    SettingsGroup(title = "备份与恢复") {
        // 模块化选择 — 抽屉弹窗
        SettingsCard(SettingsCardPosition.FIRST) {
            var showModuleSheet by remember { mutableStateOf(false) }
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("备份内容", style = MaterialTheme.typography.titleMedium)
                    Text("${selectedModules.size}/${BackupManager.Module.entries.size} 项已选", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = { showModuleSheet = true }) { Text("选择") }
            }
            if (showModuleSheet) {
                AlertDialog(
                    onDismissRequest = { showModuleSheet = false },
                    title = { Text("选择备份内容") },
                    text = {
                        Column {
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
                    },
                    confirmButton = { TextButton(onClick = { showModuleSheet = false }) { Text("确定") } },
                )
            }
        }

        // 本地备份 + 云端备份合并为一个卡片
        SettingsCard(SettingsCardPosition.LAST) {
            Column(modifier = Modifier.padding(16.dp)) {
                // === 本地备份区 ===
                Text("本地备份", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("仅保留最新一份", style = MaterialTheme.typography.bodyMedium)
                        Text("关闭则按时间戳保留多份(最多10份)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = onlyLatest, onCheckedChange = { onlyLatest = it; BackupManager.onlyLatest = it })
                }
                Spacer(Modifier.height(4.dp))
                // 自定义存储目录
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("自定义存储位置", style = MaterialTheme.typography.bodyMedium)
                        Text(if (customBackupDir.isBlank()) "默认: 应用内部存储" else {
                            // SAF content:// URI → 提取可读路径
                            try {
                                val uri = android.net.Uri.parse(customBackupDir)
                                val docId = android.provider.DocumentsContract.getTreeDocumentId(uri)
                                val split = docId.split(":")
                                if (split.size >= 2) "/storage/${if (split[0] == "primary") "emulated/0" else split[0]}/${split[1]}"
                                else customBackupDir
                            } catch (_: Exception) { customBackupDir }
                        },
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                    TextButton(onClick = { dirPicker.launch(null) }) { Text("选择") }
                    if (customBackupDir.isNotBlank()) {
                        TextButton(onClick = { customBackupDir = ""; BackupManager.customBackupDir = "" }) { Text("重置") }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Button(onClick = {
                    scope.launch {
                        busy = true; progressPercent = 0; statusText = "正在备份…"
                        runCatching { BackupManager.createBackup(context, progressCb) }
                            .onSuccess { localBackups = BackupManager.localBackups(context) }
                            .onFailure { statusText = "备份失败: ${it.message}" }
                        busy = false
                    }
                }, enabled = !busy) { Text("立即备份") }
                if (busy && progressPercent > 0) {
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(progress = { progressPercent / 100f }, modifier = Modifier.fillMaxWidth())
                }
                // 本地备份列表：固定高度滚动，淡化边框
                if (localBackups.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text("本地备份 (${localBackups.size})", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.5f),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 200.dp),
                    ) {
                        LazyColumn(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                            items(localBackups) { file ->
                                val date = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(file.lastModified()))
                                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("$date (${file.length() / 1024}KB)", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                    TextButton(onClick = {
                                        scope.launch {
                                            busy = true; progressPercent = 0; statusText = "正在恢复…"
                                            runCatching { BackupManager.restoreBackup(context, file, progressCb) }
                                                .onFailure { statusText = "恢复失败: ${it.message}" }
                                            busy = false
                                        }
                                    }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("恢复", style = MaterialTheme.typography.labelSmall) }
                                    TextButton(onClick = {
                                        // 自选目录(SAF)模式下列表里是 cacheDir 的中转副本，
                                        // 必须走 BackupManager.deleteLocalBackup 删真实文件，
                                        // 否则删的只是副本，刷新又出现（删除不生效）。
                                        val ok = BackupManager.deleteLocalBackup(context, file)
                                        localBackups = BackupManager.localBackups(context)
                                        statusText = if (ok) "已删除" else "删除失败"
                                    }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("删除", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                Spacer(Modifier.height(12.dp))

                // === WebDAV 云备份区 ===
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
                OutlinedTextField(value = webdavUrl, onValueChange = {}, label = { Text("服务器地址") }, readOnly = true, enabled = false, modifier = Modifier.fillMaxWidth(), trailingIcon = { TextButton(onClick = { showUrlDialog = true }) { Text("编辑") } }, colors = OutlinedTextFieldDefaults.colors(disabledTextColor = MaterialTheme.colorScheme.onSurface, disabledBorderColor = MaterialTheme.colorScheme.outlineVariant, disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant))
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(value = webdavUser, onValueChange = {}, label = { Text("用户名") }, readOnly = true, enabled = false, modifier = Modifier.fillMaxWidth(), trailingIcon = { TextButton(onClick = { showUserDialog = true }) { Text("编辑") } }, colors = OutlinedTextFieldDefaults.colors(disabledTextColor = MaterialTheme.colorScheme.onSurface, disabledBorderColor = MaterialTheme.colorScheme.outlineVariant, disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant))
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(value = if (webdavPass.isNotEmpty()) "••••••" else "", onValueChange = {}, label = { Text("密码/应用授权码") }, readOnly = true, enabled = false, modifier = Modifier.fillMaxWidth(), trailingIcon = { TextButton(onClick = { showPassDialog = true }) { Text("编辑") } }, colors = OutlinedTextFieldDefaults.colors(disabledTextColor = MaterialTheme.colorScheme.onSurface, disabledBorderColor = MaterialTheme.colorScheme.outlineVariant, disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant))
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(value = webdavPath, onValueChange = {}, label = { Text("远程目录") }, readOnly = true, enabled = false, modifier = Modifier.fillMaxWidth(), trailingIcon = { TextButton(onClick = { showPathDialog = true }) { Text("编辑") } }, colors = OutlinedTextFieldDefaults.colors(disabledTextColor = MaterialTheme.colorScheme.onSurface, disabledBorderColor = MaterialTheme.colorScheme.outlineVariant, disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant))
                Spacer(Modifier.height(8.dp))
                // 按钮行：三个一排，缩短文案适配窄屏
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = {
                        scope.launch {
                            busy = true; statusText = "验证凭据…"
                            WebDavBackup.checkAuth()
                                .onSuccess { statusText = "✓ 认证成功" }
                                .onFailure { statusText = "✗ ${it.message}"; webdavPass = "" }
                            busy = false
                        }
                    }, enabled = !busy && WebDavBackup.isConfigured(), modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 4.dp)) { Text("验证", style = MaterialTheme.typography.labelMedium) }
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
                    }, enabled = !busy && WebDavBackup.isConfigured(), modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 4.dp)) { Text("上传", style = MaterialTheme.typography.labelMedium) }
                    OutlinedButton(onClick = {
                        scope.launch {
                            busy = true; statusText = "获取云端列表…"
                            WebDavBackup.listRemote()
                                .onSuccess { remoteBackups = it; statusText = "云端 ${it.size} 个备份" }
                                .onFailure { statusText = "获取失败: ${it.message}" }
                            busy = false
                        }
                    }, enabled = !busy && WebDavBackup.isConfigured(), modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 4.dp)) { Text("刷新", style = MaterialTheme.typography.labelMedium) }
                }
                if (busy && progressPercent > 0) {
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(progress = { progressPercent / 100f }, modifier = Modifier.fillMaxWidth())
                }
                // 云端备份列表：同样固定高度滚动+淡化边框
                if (remoteBackups.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text("云端备份 (${remoteBackups.size})", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.5f),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 200.dp),
                    ) {
                        LazyColumn(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                            items(remoteBackups) { rb ->
                                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text(rb.name.removePrefix("taobox_").removeSuffix(".zip"), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                    TextButton(onClick = {
                                        scope.launch {
                                            busy = true; progressPercent = 0; statusText = "下载云端备份…"
                                            runCatching {
                                                val tmp = WebDavBackup.download(rb, context).getOrThrow()
                                                // 复制到本地备份目录（自选或默认），再恢复
                                                val localDir = BackupManager.resolveBackupDir(context)
                                                localDir.mkdirs()
                                                val localFile = java.io.File(localDir, rb.name)
                                                tmp.copyTo(localFile, overwrite = true)
                                                tmp.delete()
                                                localBackups = BackupManager.localBackups(context)
                                                statusText = "已保存到本地，正在恢复…"
                                                BackupManager.restoreBackup(context, localFile, progressCb)
                                            }.onFailure { statusText = "恢复失败: ${it.message}" }
                                            busy = false
                                        }
                                    }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("恢复", style = MaterialTheme.typography.labelSmall) }
                                    TextButton(onClick = {
                                        scope.launch {
                                            busy = true; statusText = "删除中…"
                                            WebDavBackup.deleteRemote(rb)
                                                .onSuccess { remoteBackups = remoteBackups.filter { it.name != rb.name }; statusText = "已删除" }
                                                .onFailure { statusText = "删除失败: ${it.message}" }
                                            busy = false
                                        }
                                    }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("删除", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
                                }
                            }
                        }
                    }
                }

                // 状态文本内嵌在同一卡片底部
                if (statusText.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(statusText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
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
