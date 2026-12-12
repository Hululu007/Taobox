package com.github.avbox.osc.backup

import android.content.Context
import com.github.avbox.osc.data.AppDataManager
import com.github.avbox.osc.util.KV
import com.github.avbox.osc.util.KVKeys
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import com.tencent.mmkv.MMKV
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 备份/恢复核心：导出 MMKV 全部键值 + Room 四表(历史/收藏/追剧/缓存) 为 ZIP。
 * 本地备份存 filesDir/backups/，WebDAV 备份由 WebDavBackup 调度。
 */
object BackupManager {

    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private const val BACKUP_DIR = "backups"
    private const val KV_FILE = "kv.json"
    private const val RECORDS_FILE = "records.json"
    private const val COLLECTS_FILE = "collects.json"
    private const val FOLLOWS_FILE = "follows.json"
    private const val META_FILE = "meta.json"
    private const val MAX_LOCAL_BACKUPS = 10
    private const val LAST_AUTO_BACKUP_KEY = "last_auto_backup_ts"
    private const val AUTO_BACKUP_DAILY_ONLY_KEY = "auto_backup_daily_only"
    private const val AUTO_BACKUP_SKIP_EXISTING_KEY = "auto_backup_skip_existing"

    // 防并发备份（参考 legado_NG Backup.mutex）
    private val mutex = kotlinx.coroutines.sync.Mutex()

    /** 自动备份频率开关：true=每天最多一次，false=每次退出都备份 */
    var dailyOnly: Boolean
        get() = com.github.avbox.osc.util.KV.get(AUTO_BACKUP_DAILY_ONLY_KEY, true)
        set(v) { com.github.avbox.osc.util.KV.put(AUTO_BACKUP_DAILY_ONLY_KEY, v) }

    /** 同天去重开关：true=云端已有今天备份则跳过，false=每次都上传覆盖 */
    var skipExisting: Boolean
        get() = com.github.avbox.osc.util.KV.get(AUTO_BACKUP_SKIP_EXISTING_KEY, true)
        set(v) { com.github.avbox.osc.util.KV.put(AUTO_BACKUP_SKIP_EXISTING_KEY, v) }

    /** 每天最多自动备份一次（dailyOnly=true时生效） */
    fun shouldAutoBackup(): Boolean {
        if (!dailyOnly) return true
        val last = com.github.avbox.osc.util.KV.get(LAST_AUTO_BACKUP_KEY, 0L)
        return last + 86400_000L < System.currentTimeMillis()
    }

    fun markAutoBackupDone() {
        com.github.avbox.osc.util.KV.put(LAST_AUTO_BACKUP_KEY, System.currentTimeMillis())
    }

    data class BackupMeta(
        val version: Int = 1,
        val appVersion: String = "",
        val timestamp: Long = System.currentTimeMillis(),
        val deviceModel: String = android.os.Build.MODEL,
        val kvCount: Int = 0,
        val recordCount: Int = 0,
        val collectCount: Int = 0,
        val followCount: Int = 0,
    )

    /** 生成备份 ZIP，返回文件路径。Mutex 防并发。 */
    suspend fun createBackup(context: Context): File = mutex.withLock {
        withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, BACKUP_DIR).apply { mkdirs() }
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(dir, "taobox_backup_$ts.zip")

        // 1. MMKV 全量导出（原始字符串值，保留编码格式）
        val store = MMKV.mmkvWithID("avbox_kv", MMKV.SINGLE_PROCESS_MODE)
        val keys = store.allKeys() ?: emptyArray()
        val kvMap = LinkedHashMap<String, String?>()
        for (key in keys) {
            // 跳过 BootGuard 运行时状态（不应跨设备恢复）
            if (key.startsWith("boot_")) continue
            kvMap[key] = store.decodeString(key)
        }

        // 2. Room 四表全量
        val db = AppDataManager.get()
        val records = db.getVodRecordDao().getAll(null, Int.MAX_VALUE)
        val collects = db.getVodCollectDao().getAll()
        val follows = db.getVodFollowDao().getAll()

        val meta = BackupMeta(
            appVersion = try {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
            } catch (_: Exception) { "" },
            kvCount = kvMap.size,
            recordCount = records.size,
            collectCount = collects.size,
            followCount = follows.size,
        )

        ZipOutputStream(file.outputStream().buffered()).use { zos ->
            zos.putNextEntry(ZipEntry(META_FILE))
            zos.write(gson.toJson(meta).toByteArray())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry(KV_FILE))
            zos.write(gson.toJson(kvMap).toByteArray())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry(RECORDS_FILE))
            zos.write(gson.toJson(records).toByteArray())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry(COLLECTS_FILE))
            zos.write(gson.toJson(collects).toByteArray())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry(FOLLOWS_FILE))
            zos.write(gson.toJson(follows).toByteArray())
            zos.closeEntry()
        }

        // 清理旧本地备份
        dir.listFiles()?.filter { it.name.startsWith("taobox_backup_") && it.extension == "zip" }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(MAX_LOCAL_BACKUPS)
            ?.forEach { it.delete() }

        file
        }
    }

    /** 从 ZIP 恢复，返回恢复统计。覆盖式恢复（REPLACE）。 */
    suspend fun restoreBackup(context: Context, zipFile: File): RestoreResult = withContext(Dispatchers.IO) {
        var kvCount = 0; var recordCount = 0; var collectCount = 0; var followCount = 0
        val store = MMKV.mmkvWithID("avbox_kv", MMKV.SINGLE_PROCESS_MODE)
        val db = AppDataManager.get()

        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                // ZIP路径穿越防护（参考legado_NG safeFile）：只允许已知文件名，拒绝../和绝对路径
                val name = entry.name
                if (name.contains("..") || name.startsWith("/") || name.startsWith("\\")) {
                    zis.closeEntry(); entry = zis.nextEntry; continue
                }
                val content = zis.readBytes().toString(Charsets.UTF_8)
                when (entry.name) {
                    KV_FILE -> {
                        val map: Map<String, String?> = gson.fromJson(content, object : TypeToken<Map<String, String?>>() {}.type)
                        for ((key, value) in map) {
                            if (key.startsWith("boot_")) continue
                            if (value != null) store.encode(key, value) else store.removeValueForKey(key)
                            kvCount++
                        }
                    }
                    RECORDS_FILE -> {
                        val list: List<com.github.avbox.osc.data.VodRecord> = gson.fromJson(content, object : TypeToken<List<com.github.avbox.osc.data.VodRecord>>() {}.type)
                        // 先清再插，避免id=0自增导致重复而非覆盖
                        db.getVodRecordDao().deleteAll(null)
                        for (r in list) { r.id = 0; db.getVodRecordDao().insert(r) }
                        recordCount = list.size
                    }
                    COLLECTS_FILE -> {
                        val list: List<com.github.avbox.osc.data.VodCollect> = gson.fromJson(content, object : TypeToken<List<com.github.avbox.osc.data.VodCollect>>() {}.type)
                        db.getVodCollectDao().deleteAll()
                        for (r in list) { r.id = 0; db.getVodCollectDao().insert(r) }
                        collectCount = list.size
                    }
                    FOLLOWS_FILE -> {
                        val list: List<com.github.avbox.osc.data.VodFollow> = gson.fromJson(content, object : TypeToken<List<com.github.avbox.osc.data.VodFollow>>() {}.type)
                        db.getVodFollowDao().deleteAllRecords()
                        for (r in list) { r.id = 0; db.getVodFollowDao().insert(r) }
                        followCount = list.size
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        RestoreResult(kvCount, recordCount, collectCount, followCount)
    }

    data class RestoreResult(val kvCount: Int, val recordCount: Int, val collectCount: Int, val followCount: Int)

    fun localBackups(context: Context): List<File> =
        File(context.filesDir, BACKUP_DIR).listFiles()
            ?.filter { it.name.startsWith("taobox_backup_") && it.extension == "zip" }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
}
