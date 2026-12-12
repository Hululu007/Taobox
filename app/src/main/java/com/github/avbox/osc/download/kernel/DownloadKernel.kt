package com.github.avbox.osc.download.kernel

import com.github.avbox.osc.util.DiagLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 统一的下载门面：探测 / 测速 / 解析 / 下载 / 加速 / 断点续传 都走这里。
 *
 * 现状痛点（本次要根治的）：
 *  - 有的源能探到大小、有的探不到（探测方式不统一）
 *  - 有的源能测速、有的不能（测速标准不统一）
 *  - 测速与探测对同一直链给出的结论可能不一致
 *
 * 现在统一为：
 *  - 探测：GhostProbe.probe()（HEAD → GET Range → 采样估算 → 清单解析 → Python协议）
 *  - 测速：GhostProbe.speed()（统一取前 8MB 算速）
 *  - 下载：Ghost 内核（动态拆分 + 自动加速 + 严格 Range + .ghd 断点）
 *  - 原 FmDownload 保留为回退（Ghost 内核失败时自动切回）
 */
object DownloadKernel {

    private const val TAG = "DlKernel"

    /** 探测结果。 */
    typealias ProbeResult = GhostProbe.Result

    /** 测速结果。 */
    typealias SpeedResult = GhostProbe.SpeedResult

    /** 探测链接（统一入口）。 */
    suspend fun probe(url: String, headers: Map<String, String> = emptyMap()): ProbeResult =
        GhostProbe.probe(url, headers)

    /** 测速（统一入口）。 */
    suspend fun speed(url: String, headers: Map<String, String> = emptyMap()): SpeedResult =
        GhostProbe.speed(url, headers)

    /** 解析链接（HLS/DASH 清单 / 磁力链元数据）。 */
    suspend fun resolve(url: String, headers: Map<String, String> = emptyMap()): String {
        val proto = GhostProbe.detectProtocol(url)
        return when (proto) {
            "magnet", "ed2k" -> GhostPython.parseMagnet(url)
            "hls" -> runCatching {
                val hls = com.github.avbox.osc.download.HlsDownloader(headers)
                val playlist = hls.parse(url)
                org.json.JSONObject().apply {
                    put("ok", true)
                    put("protocol", "hls")
                    put("segments", playlist.segments.size)
                    put("duration", playlist.totalDurationSec)
                    put("variants", playlist.variants.size)
                }.toString()
            }.getOrElse { """{"ok":false,"error":"${it.message}"}""" }
            "dash" -> GhostPython.probe(url)
            else -> org.json.JSONObject().apply {
                put("ok", true)
                put("protocol", "http")
            }.toString()
        }
    }

    /**
     * 用 Ghost 内核下载直链（带完整进度回调）。
     *
     * @param url 直链
     * @param target 目标文件
     * @param headers 请求头
     * @param record .ghd 断点记录（可空）
     * @param onProgress 进度回调（已下载，总大小，速度）
     * @param isCanceled 取消判定
     */
    suspend fun download(
        url: String,
        target: File,
        headers: Map<String, String> = emptyMap(),
        record: File? = null,
        onProgress: (downloaded: Long, total: Long, speed: Long) -> Unit = { _, _, _ -> },
        isCanceled: () -> Boolean = { false },
    ): GhostDownloader.Result = withContext(Dispatchers.IO) {
        val dl = GhostDownloader(
            headers = headers,
            maxWorkers = GhostConfig.workers * 2,
            initialWorkers = GhostConfig.workers,
        )
        // 取消监测
        val watcher = Thread {
            while (!isCanceled()) {
                try {
                    Thread.sleep(200)
                } catch (_: InterruptedException) {
                    break
                }
            }
            if (isCanceled()) dl.cancel()
        }
        watcher.isDaemon = true
        watcher.start()
        try {
            dl.download(url, target, record, object : GhostDownloader.ProgressListener {
                override fun onProgress(downloaded: Long, total: Long, speedBytesPerSec: Long) {
                    onProgress(downloaded, total, speedBytesPerSec)
                }
            })
        } finally {
            watcher.interrupt()
        }
    }

    /**
     * 带自动回退的下载：Ghost 内核失败时切回原 FmDownload。
     *
     * @param fallback 原内核回退函数
     */
    suspend fun downloadWithFallback(
        url: String,
        target: File,
        headers: Map<String, String> = emptyMap(),
        record: File? = null,
        onProgress: (downloaded: Long, total: Long, speed: Long) -> Unit = { _, _, _ -> },
        isCanceled: () -> Boolean = { false },
        fallback: suspend () -> Boolean,
    ): Boolean {
        val r = download(url, target, headers, record, onProgress, isCanceled)
        if (r.success) return true
        // 永久错误（404/403 等）直接失败，不浪费回退
        if (GhostErrors.isPermanentError(r.error)) {
            DiagLog.i(TAG, "permanent error, skip fallback: ${r.error}")
            return false
        }
        DiagLog.i(TAG, "ghost kernel failed (${r.error}), fallback to FmDownload")
        return fallback()
    }
}
