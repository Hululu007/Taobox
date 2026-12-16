package com.github.avbox.osc.backup

import android.content.Context
import android.util.Base64
import com.github.avbox.osc.data.AppDataManager
import com.github.avbox.osc.util.AppLog
import com.github.avbox.osc.util.KV
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import com.tencent.mmkv.MMKV
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 备份/恢复核心。参考 legado_NG Backup/BackupResources/BackupModules。
 * 7项补全：认证预检、解压体积限制、清单哈希校验、模块化选择、AES加密、onlyLatest、忽略设备配置、进度回调。
 */
object BackupManager {

    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private const val BACKUP_DIR = "backups"
    private const val KV_FILE = "kv.json"
    private const val RECORDS_FILE = "records.json"
    private const val COLLECTS_FILE = "collects.json"
    private const val FOLLOWS_FILE = "follows.json"
    private const val META_FILE = "meta.json"
    private const val MANIFEST_FILE = "manifest.json"
    private const val MAX_LOCAL_BACKUPS = 10
    private const val LAST_AUTO_BACKUP_KEY = "last_auto_backup_ts"
    private const val AUTO_BACKUP_DAILY_ONLY_KEY = "auto_backup_daily_only"
    private const val AUTO_BACKUP_SKIP_EXISTING_KEY = "auto_backup_skip_existing"
    private const val ONLY_LATEST_KEY = "backup_only_latest"
    private const val MODULES_KEY = "backup_modules"
    private const val CUSTOM_DIR_KEY = "backup_custom_dir"

    /** 自定义本地备份存储目录（SAF URI），空=默认内部存储 */
    var customBackupDir: String
        get() = KV.get(CUSTOM_DIR_KEY, "")
        set(v) { KV.put(CUSTOM_DIR_KEY, v) }

    // 解压安全限制（参考 legado_NG BackupResources）
    private const val MAX_FILE_SIZE = 256L * 1024 * 1024   // 单文件256MB
    private const val MAX_TOTAL_SIZE = 1024L * 1024 * 1024  // 总计1GB
    private const val MAX_ENTRIES = 10000

    // AES密钥派生自设备Android ID（跨设备恢复时敏感字段需重新填写）
    private val aesKey by lazy {
        val id = android.provider.Settings.Secure.getString(
            com.github.avbox.osc.util.AppContextHolder.context()?.contentResolver,
            android.provider.Settings.Secure.ANDROID_ID
        ) ?: "taobox_default_key"
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).copyOf(16)
    }

    private val mutex = kotlinx.coroutines.sync.Mutex()

    var dailyOnly: Boolean
        get() = KV.get(AUTO_BACKUP_DAILY_ONLY_KEY, true)
        set(v) { KV.put(AUTO_BACKUP_DAILY_ONLY_KEY, v) }

    var skipExisting: Boolean
        get() = KV.get(AUTO_BACKUP_SKIP_EXISTING_KEY, true)
        set(v) { KV.put(AUTO_BACKUP_SKIP_EXISTING_KEY, v) }

    /** onlyLatest: true=固定文件名只留最新，false=按时间戳保留多份 */
    var onlyLatest: Boolean
        get() = KV.get(ONLY_LATEST_KEY, false)
        set(v) { KV.put(ONLY_LATEST_KEY, v) }

    // 模块化选择（参考 legado_NG BackupModules）
    enum class Module(val id: String, val label: String) {
        SOURCES("sources", "订阅源与API"),
        HISTORY("history", "播放历史"),
        COLLECTS("collects", "收藏"),
        FOLLOWS("follows", "追剧"),
        SETTINGS("settings", "设置选项"),
    }

    fun selectedModules(): Set<String> {
        val saved = KV.get(MODULES_KEY, "")
        return if (saved.isBlank()) Module.entries.map { it.id }.toSet()
        else saved.split(",").filter { id -> Module.entries.any { it.id == id } }.toSet()
    }

    fun setSelectedModules(ids: Set<String>) {
        KV.put(MODULES_KEY, ids.sorted().joinToString(","))
    }

    // 忽略的设备相关配置键（跨设备恢复不合适）
    private val deviceSpecificKeys = setOf(
        "theme_mode", "theme_source", "theme_seed", "theme_palette_style", "theme_pure_black",
        "liquid_glass_navbar", "liquid_glass_controls", "liquid_glass_blur",
        "liquid_glass_distortion", "liquid_glass_translucency", "liquid_glass_dispersion",
        "search_threads", "download_threads", "play_connections", "offline_concurrency",
        "hide_status_bar", "gesture_control_disabled", "nav_animation_disabled",
        "pip_on_leave", "detail_play_fullscreen", "splash_custom_enabled",
        "splash_custom_uri", "splash_custom_is_video", "splash_custom_duration_ms",
        "splash_custom_video_muted", "boot_",
    )

    // 需要AES加密的敏感键
    private val sensitiveKeys = setOf("webdav_pass", "ai_api_key", "tmdb_api_key", "danmu_ddp_secret")

    fun shouldAutoBackup(): Boolean {
        if (!dailyOnly) return true
        val last = KV.get(LAST_AUTO_BACKUP_KEY, 0L)
        return last + 86400_000L < System.currentTimeMillis()
    }

    fun markAutoBackupDone() { KV.put(LAST_AUTO_BACKUP_KEY, System.currentTimeMillis()) }

    data class BackupMeta(
        val version: Int = 2,
        val appVersion: String = "",
        val timestamp: Long = System.currentTimeMillis(),
        val deviceModel: String = android.os.Build.MODEL,
        val modules: Set<String> = emptySet(),
        val kvCount: Int = 0,
        val recordCount: Int = 0,
        val collectCount: Int = 0,
        val followCount: Int = 0,
    )

    /** 进度回调 */
    fun interface ProgressCallback { fun onProgress(percent: Int, message: String) }

    /** 解析本地备份目录：自定义路径优先，否则默认内部存储 */
    fun resolveBackupDir(context: Context): File {
        val custom = customBackupDir
        if (custom.isNotBlank()) {
            try {
                // SAF tree URI → 通过DocumentFile获取实际可写路径
                val uri = android.net.Uri.parse(custom)
                if (custom.startsWith("content://")) {
                    val tree = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, uri)
                    if (tree != null && tree.canWrite()) {
                        // DocumentFile.uri对应的实际文件系统路径
                        val docId = android.provider.DocumentsContract.getTreeDocumentId(uri)
                        // 外部存储: /storage/emulated/0/xxx 格式
                        val split = docId.split(":")
                        if (split.size >= 2) {
                            val root = if (split[0] == "primary") "/storage/emulated/0" else "/storage/${split[0]}"
                            val path = "$root/${split[1]}/backups"
                            val dir = File(path)
                            dir.mkdirs()
                            if (dir.canWrite()) return dir
                        }
                    }
                } else if (custom.startsWith("file://")) {
                    val dir = File(android.net.Uri.parse(custom).path ?: "")
                    dir.mkdirs()
                    if (dir.canWrite()) return dir
                } else if (custom.startsWith("/")) {
                    val dir = File(custom)
                    dir.mkdirs()
                    if (dir.canWrite()) return dir
                }
            } catch (e: Exception) {
                AppLog.e("Backup", "自定义备份目录解析失败，回退内部存储: ${e.message}")
            }
        }
        return File(context.filesDir, BACKUP_DIR).apply { mkdirs() }
    }

    /** 将备份文件写入指定目录（支持SAF content://） */
    fun writeBackupToDir(context: Context, source: File, targetDir: File): File {
        val target = File(targetDir, source.name)
        source.copyTo(target, overwrite = true)
        return target
    }

    suspend fun createBackup(context: Context, progress: ProgressCallback? = null): File = mutex.withLock {
        withContext(Dispatchers.IO) {
            val modules = selectedModules()
            require(modules.isNotEmpty()) { "请至少选择一个备份模块" }
            progress?.onProgress(5, "准备备份…")

            // 始终先写到内部存储（避免Scoped Storage EPERM）
            val internalDir = File(context.filesDir, BACKUP_DIR).apply { mkdirs() }
            val fileName = if (onlyLatest) "taobox_backup_latest.zip"
            else "taobox_backup_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.zip"
            val file = File(internalDir, fileName)

            val store = MMKV.mmkvWithID("avbox_kv", MMKV.SINGLE_PROCESS_MODE)
            val keys = store.allKeys() ?: emptyArray()
            val kvMap = LinkedHashMap<String, String?>()
            for (key in keys) {
                if (deviceSpecificKeys.any { key.startsWith(it) }) continue
                if (Module.SETTINGS.id !in modules && !sensitiveKeys.contains(key)) continue
                if (Module.SOURCES.id !in modules && (key == "api_url" || key == "subscribe_list" || key == "live_subscribe_list" || key == "api_history")) continue
                var value = store.decodeString(key)
                // AES加密敏感字段
                if (value != null && sensitiveKeys.contains(key)) {
                    value = "AES:" + aesEncrypt(value)
                }
                kvMap[key] = value
            }
            progress?.onProgress(30, "导出设置 ${kvMap.size} 项…")

            val db = AppDataManager.get()
            val records = if (Module.HISTORY.id in modules) db.getVodRecordDao().getAll(null, Int.MAX_VALUE) else emptyList()
            val collects = if (Module.COLLECTS.id in modules) db.getVodCollectDao().getAll() else emptyList()
            val follows = if (Module.FOLLOWS.id in modules) db.getVodFollowDao().getAll() else emptyList()
            progress?.onProgress(50, "导出数据…")

            val meta = BackupMeta(
                appVersion = try { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "" } catch (_: Exception) { "" },
                modules = modules,
                kvCount = kvMap.size, recordCount = records.size, collectCount = collects.size, followCount = follows.size,
            )

            // 构建文件内容映射用于哈希清单
            val contents = linkedMapOf<String, ByteArray>()
            contents[META_FILE] = gson.toJson(meta).toByteArray()
            contents[KV_FILE] = gson.toJson(kvMap).toByteArray()
            if (records.isNotEmpty()) contents[RECORDS_FILE] = gson.toJson(records).toByteArray()
            if (collects.isNotEmpty()) contents[COLLECTS_FILE] = gson.toJson(collects).toByteArray()
            if (follows.isNotEmpty()) contents[FOLLOWS_FILE] = gson.toJson(follows).toByteArray()

            // SHA256清单（参考 legado_NG BackupResources.finishManifest）
            val manifest = contents.mapValues { (_, bytes) ->
                MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            }
            contents[MANIFEST_FILE] = gson.toJson(manifest).toByteArray()

            ZipOutputStream(file.outputStream().buffered()).use { zos ->
                for ((name, bytes) in contents) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(bytes)
                    zos.closeEntry()
                }
            }
            progress?.onProgress(90, "打包完成")

            // 清理旧本地备份（内部存储）
            val keepCount = if (onlyLatest) 1 else MAX_LOCAL_BACKUPS
            internalDir.listFiles()?.filter { it.name.startsWith("taobox_backup_") && it.extension == "zip" }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(keepCount)
                ?.forEach { it.delete() }

            // 如果选了自定义SAF目录，通过ContentResolver复制过去（避免EPERM）
            val custom = customBackupDir
            if (custom.isNotBlank() && custom.startsWith("content://")) {
                try {
                    val treeUri = android.net.Uri.parse(custom)
                    val tree = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, treeUri)
                    if (tree != null && tree.canWrite()) {
                        // onlyLatest时先删SAF里所有旧备份
                        if (onlyLatest) {
                            tree.listFiles().filter { it.isFile && it.name?.startsWith("taobox_backup_") == true && it.name?.endsWith(".zip") == true }
                                .forEach { it.delete() }
                        } else {
                            tree.findFile(fileName)?.delete()
                        }
                        val dest = tree.createFile("application/zip", fileName)
                        if (dest != null) {
                            context.contentResolver.openOutputStream(dest.uri)?.use { out ->
                                file.inputStream().use { it.copyTo(out) }
                            }
                        }
                        // SAF也按keepCount清理
                        tree.listFiles().filter { it.isFile && it.name?.startsWith("taobox_backup_") == true && it.name?.endsWith(".zip") == true }
                            .sortedByDescending { it.lastModified() }
                            .drop(keepCount)
                            .forEach { it.delete() }
                    }
                } catch (e: Exception) {
                    // SAF 复制失败不影响内部备份，但必须留痕——否则用户"云目录没有备份"无线索
                    AppLog.e("Backup", "SAF 备份复制失败: ${e.message}")
                }
            }

            progress?.onProgress(100, "备份成功: ${file.name}")
            file
        }
    }

    suspend fun restoreBackup(context: Context, zipFile: File, progress: ProgressCallback? = null): RestoreResult = withContext(Dispatchers.IO) {
        var kvCount = 0; var recordCount = 0; var collectCount = 0; var followCount = 0
        val store = MMKV.mmkvWithID("avbox_kv", MMKV.SINGLE_PROCESS_MODE)
        val db = AppDataManager.get()
        var totalSize = 0L; var entryCount = 0
        val fileContents = mutableMapOf<String, ByteArray>()

        progress?.onProgress(5, "读取备份…")
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name
                if (name.contains("..") || name.startsWith("/") || name.startsWith("\\")) {
                    zis.closeEntry(); entry = zis.nextEntry; continue
                }
                entryCount++
                require(entryCount <= MAX_ENTRIES) { "备份条目过多($entryCount)" }
                val bytes = zis.readBytes()
                totalSize += bytes.size
                require(bytes.size <= MAX_FILE_SIZE) { "单文件过大: $name (${bytes.size})" }
                require(totalSize <= MAX_TOTAL_SIZE) { "备份总体积过大($totalSize)" }
                fileContents[name] = bytes
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        progress?.onProgress(20, "校验完整性…")

        // 哈希校验（如果有manifest）
        val manifestBytes = fileContents[MANIFEST_FILE]
        if (manifestBytes != null) {
            val manifest: Map<String, String> = gson.fromJson(manifestBytes.toString(Charsets.UTF_8), object : TypeToken<Map<String, String>>() {}.type)
            for ((name, expectedHash) in manifest) {
                val actual = fileContents[name] ?: continue
                val hash = MessageDigest.getInstance("SHA-256").digest(actual).joinToString("") { "%02x".format(it) }
                require(hash == expectedHash) { "文件校验失败: $name" }
            }
        }
        progress?.onProgress(30, "恢复数据…")

        // 读meta获取模块信息
        val metaBytes = fileContents[META_FILE]
        val meta = if (metaBytes != null) gson.fromJson(metaBytes.toString(Charsets.UTF_8), BackupMeta::class.java) else null
        val modules = meta?.modules ?: Module.entries.map { it.id }.toSet()

        fileContents[KV_FILE]?.let { bytes ->
            val map: Map<String, String?> = gson.fromJson(bytes.toString(Charsets.UTF_8), object : TypeToken<Map<String, String?>>() {}.type)
            for ((key, rawValue) in map) {
                if (deviceSpecificKeys.any { key.startsWith(it) }) continue
                var value = rawValue
                // AES解密
                if (value != null && value.startsWith("AES:")) {
                    value = runCatching { aesDecrypt(value.removePrefix("AES:")) }.getOrNull()
                }
                if (value != null) store.encode(key, value) else store.removeValueForKey(key)
                kvCount++
            }
        }
        progress?.onProgress(50, "恢复设置 $kvCount 项…")

        if (Module.HISTORY.id in modules) fileContents[RECORDS_FILE]?.let { bytes ->
            val list: List<com.github.avbox.osc.data.VodRecord> = gson.fromJson(bytes.toString(Charsets.UTF_8), object : TypeToken<List<com.github.avbox.osc.data.VodRecord>>() {}.type)
            db.getVodRecordDao().deleteAll(null)
            for (r in list) { r.id = 0; db.getVodRecordDao().insert(r) }
            recordCount = list.size
        }
        if (Module.COLLECTS.id in modules) fileContents[COLLECTS_FILE]?.let { bytes ->
            val list: List<com.github.avbox.osc.data.VodCollect> = gson.fromJson(bytes.toString(Charsets.UTF_8), object : TypeToken<List<com.github.avbox.osc.data.VodCollect>>() {}.type)
            db.getVodCollectDao().deleteAll()
            for (r in list) { r.id = 0; db.getVodCollectDao().insert(r) }
            collectCount = list.size
        }
        if (Module.FOLLOWS.id in modules) fileContents[FOLLOWS_FILE]?.let { bytes ->
            val list: List<com.github.avbox.osc.data.VodFollow> = gson.fromJson(bytes.toString(Charsets.UTF_8), object : TypeToken<List<com.github.avbox.osc.data.VodFollow>>() {}.type)
            db.getVodFollowDao().deleteAllRecords()
            for (r in list) { r.id = 0; db.getVodFollowDao().insert(r) }
            followCount = list.size
        }
        progress?.onProgress(100, "恢复完成: KV$kvCount 历史$recordCount 收藏$collectCount 追剧$followCount")
        RestoreResult(kvCount, recordCount, collectCount, followCount)
    }

    data class RestoreResult(val kvCount: Int, val recordCount: Int, val collectCount: Int, val followCount: Int)

    fun localBackups(context: Context): List<File> {
        val custom = customBackupDir
        // 有SAF自选目录时只列SAF（内部存储是中转副本，不重复显示）
        if (custom.isNotBlank() && custom.startsWith("content://")) {
            try {
                val tree = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, android.net.Uri.parse(custom))
                val safFiles = tree?.listFiles()?.filter {
                    it.isFile && it.name?.startsWith("taobox_backup_") == true && it.name?.endsWith(".zip") == true
                }?.mapNotNull { doc ->
                    val tmp = File(context.cacheDir, "saf_${doc.name}")
                    if (!tmp.exists()) {
                        context.contentResolver.openInputStream(doc.uri)?.use { input ->
                            tmp.outputStream().use { input.copyTo(it) }
                        }
                    }
                    if (tmp.exists()) tmp else null
                } ?: emptyList()
                return safFiles.sortedByDescending { it.lastModified() }
            } catch (_: Exception) {}
        }
        // 无SAF时列内部存储
        return File(context.filesDir, BACKUP_DIR).listFiles()
            ?.filter { it.name.startsWith("taobox_backup_") && it.extension == "zip" }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    /**
     * 删除一个本地备份。
     *
     * 关键：SAF（自选目录）模式下，列表里显示的是 cacheDir 里的中转副本（saf_xxx.zip），
     * 直接 file.delete() 删的只是副本，真文件还在 —— 表现就是「删除不生效、刷新又出现」。
     * 所以这里按当前存储模式分别处理：
     *  - SAF 模式：用去掉 saf_ 前缀的真实文件名，到 SAF 目录里删真文件，再删中转副本
     *  - 内部存储模式：直接删文件
     * 返回是否真的删掉了。
     */
    fun deleteLocalBackup(context: Context, file: File): Boolean {
        val custom = customBackupDir
        if (custom.isNotBlank() && custom.startsWith("content://")) {
            // 中转副本名 = saf_<真实文件名>
            val realName = file.name.removePrefix("saf_")
            var ok = false
            try {
                val tree = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, android.net.Uri.parse(custom))
                tree?.listFiles()?.firstOrNull { it.isFile && it.name == realName }?.let { doc ->
                    ok = doc.delete()
                }
            } catch (_: Exception) {
                ok = false
            }
            file.delete() // 清掉中转副本
            return ok
        }
        return file.delete()
    }

    private fun aesEncrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"))
        return Base64.encodeToString(cipher.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    private fun aesDecrypt(encoded: String): String {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"))
        return String(cipher.doFinal(Base64.decode(encoded, Base64.NO_WRAP)))
    }
}
