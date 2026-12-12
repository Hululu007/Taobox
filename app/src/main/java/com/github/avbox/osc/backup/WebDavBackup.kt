package com.github.avbox.osc.backup

import android.content.Context
import com.github.avbox.osc.util.KV
import com.github.avbox.osc.util.KVKeys
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * WebDAV 备份（坚果云等标准 WebDAV 服务）。
 * 每次退出 App 自动上传，每天保留最新一版，保留最近 30 天。
 */
object WebDavBackup {

    private const val WEBDAV_URL_KEY = "webdav_url"
    private const val WEBDAV_USER_KEY = "webdav_user"
    private const val WEBDAV_PASS_KEY = "webdav_pass"
    private const val WEBDAV_PATH_KEY = "webdav_path"
    private const val WEBDAV_ENABLED_KEY = "webdav_backup_enabled"
    private const val MAX_DAYS = 30

    var url: String
        get() = KV.get(WEBDAV_URL_KEY, "")
        set(v) { KV.put(WEBDAV_URL_KEY, v) }
    var user: String
        get() = KV.get(WEBDAV_USER_KEY, "")
        set(v) { KV.put(WEBDAV_USER_KEY, v) }
    var pass: String
        get() = KV.get(WEBDAV_PASS_KEY, "")
        set(v) { KV.put(WEBDAV_PASS_KEY, v) }
    var path: String
        get() = KV.get(WEBDAV_PATH_KEY, "/taobox_backups/")
        set(v) { KV.put(WEBDAV_PATH_KEY, v) }
    var enabled: Boolean
        get() = KV.get(WEBDAV_ENABLED_KEY, false)
        set(v) { KV.put(WEBDAV_ENABLED_KEY, v) }

    fun isConfigured(): Boolean = url.isNotBlank() && user.isNotBlank() && pass.isNotBlank()

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private fun authHeader(): String = Credentials.basic(user, pass)

    private fun baseUrl(): String {
        val u = url.trimEnd('/')
        val p = path.trim('/')
        return "$u/$p/"
    }

    /** 上传备份文件，文件名按日期+设备名命名（同一天覆盖）。 */
    suspend fun upload(context: Context, file: File): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val dateStr = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
            val deviceName = android.os.Build.MODEL.replace(Regex("[^a-zA-Z0-9_-]"), "_")
            val remoteName = "taobox_${dateStr}_${deviceName}.zip"
            val remoteUrl = baseUrl() + remoteName

            // 确保远程目录存在（MKCOL）
            ensureRemoteDir()

            // PUT 上传
            val req = Request.Builder()
                .url(remoteUrl)
                .header("Authorization", authHeader())
                .put(file.readBytes().toRequestBody("application/zip".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    // 认证失败清除密码（参考legado_NG），防止反复用错误凭据请求
                    pass = ""
                    error("WebDAV 认证失败(${resp.code})，请重新填写密码/应用授权码")
                }
                if (!resp.isSuccessful && resp.code != 201 && resp.code != 204) {
                    error("WebDAV PUT ${resp.code}: ${resp.body?.string()?.take(200)}")
                }
            }

            // 清理超过30天的旧备份
            cleanupOldBackups()

            remoteName
        }
    }

    /** 认证预检：PROPFIND Depth:0 验证凭据有效（参考 legado_NG WebDav.check） */
    suspend fun checkAuth(): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(baseUrl())
                .header("Authorization", authHeader())
                .header("Depth", "0")
                .method("PROPFIND", null)
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    pass = ""
                    error("认证失败(${resp.code})，请重新填写密码/应用授权码")
                }
                resp.isSuccessful || resp.code == 207
            }
        }
    }

    /** 检查云端是否已有指定文件名的备份（PROPFIND Depth:0） */
    suspend fun hasBackup(remoteName: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(baseUrl() + remoteName)
                .header("Authorization", authHeader())
                .header("Depth", "0")
                .method("PROPFIND", null)
                .build()
            client.newCall(req).execute().use { it.isSuccessful || it.code == 207 }
        }.getOrDefault(false)
    }

    /** 确保远程目录存在，不存在则 MKCOL 创建（参考 legado_NG makeAsDir） */
    private suspend fun ensureRemoteDir() {
        val dirUrl = baseUrl()
        // PROPFIND Depth:0 检查目录是否存在
        val checkReq = Request.Builder()
            .url(dirUrl)
            .header("Authorization", authHeader())
            .header("Depth", "0")
            .method("PROPFIND", null)
            .build()
        val exists = client.newCall(checkReq).execute().use { it.isSuccessful || it.code == 207 }
        if (!exists) {
            val mkcolReq = Request.Builder()
                .url(dirUrl)
                .header("Authorization", authHeader())
                .method("MKCOL", null)
                .build()
            client.newCall(mkcolReq).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 201 && resp.code != 405) {
                    error("MKCOL ${resp.code}: 无法创建远程目录")
                }
            }
        }
    }

    /** PROPFIND 列出远程备份文件。 */
    suspend fun listRemote(): Result<List<RemoteBackup>> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(baseUrl())
                .header("Authorization", authHeader())
                .header("Depth", "1")
                .method("PROPFIND", null)
                .build()
            val body = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 207) error("PROPFIND ${resp.code}")
                resp.body?.string() ?: ""
            }
            // 简单 XML 解析提取 href + getlastmodified
            val hrefPattern = Regex("<(?:[Dd]:)?href>([^<]+)</(?:[Dd]:)?href>", RegexOption.IGNORE_CASE)
            val datePattern = Regex("<(?:[Dd]:)?getlastmodified>([^<]+)</(?:[Dd]:)?getlastmodified>", RegexOption.IGNORE_CASE)
            val hrefs = hrefPattern.findAll(body).map { it.groupValues[1] }.toList()
            val dates = datePattern.findAll(body).map { it.groupValues[1] }.toList()
            hrefs.zip(dates).mapNotNull { (href, date) ->
                val name = href.substringAfterLast('/')
                if (name.startsWith("taobox_") && name.endsWith(".zip")) {
                    RemoteBackup(name, href, date)
                } else null
            }.sortedByDescending { it.name }
        }
    }

    /** 下载远程备份到本地临时文件。 */
    suspend fun download(remote: RemoteBackup, context: Context): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val fullUrl = if (remote.href.startsWith("http")) remote.href
            else url.trimEnd('/') + remote.href
            val req = Request.Builder()
                .url(fullUrl)
                .header("Authorization", authHeader())
                .get()
                .build()
            val tmp = File(context.cacheDir, "restore_${remote.name}")
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("GET ${resp.code}")
                tmp.outputStream().use { out -> resp.body?.byteStream()?.copyTo(out) }
            }
            tmp
        }
    }

    /** 删除远程备份文件 */
    suspend fun deleteRemote(remote: RemoteBackup): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val fullUrl = if (remote.href.startsWith("http")) remote.href else url.trimEnd('/') + remote.href
            val req = Request.Builder()
                .url(fullUrl)
                .header("Authorization", authHeader())
                .delete()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 204 && resp.code != 404) error("DELETE ${resp.code}")
            }
        }
    }

    private suspend fun cleanupOldBackups() {
        val remotes = listRemote().getOrNull() ?: return
        val cutoff = System.currentTimeMillis() - MAX_DAYS * 86400_000L
        for (r in remotes) {
            // 从文件名提取日期 taobox_YYYYMMDD.zip
            val dateStr = r.name.removePrefix("taobox_").removeSuffix(".zip")
            val ts = try { SimpleDateFormat("yyyyMMdd", Locale.US).parse(dateStr)?.time ?: 0L } catch (_: Exception) { 0L }
            if (ts in 1..cutoff) {
                val fullUrl = if (r.href.startsWith("http")) r.href else url.trimEnd('/') + r.href
                val req = Request.Builder()
                    .url(fullUrl)
                    .header("Authorization", authHeader())
                    .delete()
                    .build()
                runCatching { client.newCall(req).execute().close() }
            }
        }
    }

    data class RemoteBackup(val name: String, val href: String, val lastModified: String)
}
