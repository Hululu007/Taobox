package com.github.avbox.osc.download.engine

import com.github.avbox.osc.download.HlsPlaylist
import com.github.avbox.osc.download.HlsDownloader
import com.github.avbox.osc.util.DiagLog
import java.io.File

/**
 * HLS 引擎门面：默认 HlsDownloader（主线程按序写盘，久经考验）；
 * downloadFast 走 GhostHlsEngine（并发抢队列，失败回退调用方决定）。
 * HlsDownloader 本体一行未改。
 */
class HlsEngine(private val headers: Map<String, String>) {

    private val hls = HlsDownloader(headers)

    fun isHls(url: String, contentType: String? = null): Boolean = hls.isHls(url, contentType)

    fun probeIsPlaylist(url: String): Boolean = hls.probeIsPlaylist(url)

    fun parse(url: String, depth: Int = 0): HlsPlaylist = hls.parse(url, depth)

    /** 302 加固解析：相对分片/密钥用响应后的最终 URL 当 base。 */
    fun parseWithRedirectBase(url: String): HlsPlaylist = hls.parseWithRedirectBase(url)

    fun estimateTotalBytes(playlist: HlsPlaylist): Long = hls.estimateTotalBytes(playlist)

    fun probeVideoTotalBytes(playlist: HlsPlaylist): Long = hls.probeVideoTotalBytes(playlist)

    fun download(
        playlist: HlsPlaylist,
        out: File,
        onProgress: (written: Long) -> Unit,
        isCanceled: () -> Boolean,
        resumeState: File?,
    ): Int = hls.download(playlist, out, onProgress = onProgress, isCanceled = isCanceled, resumeState = resumeState)

    /**
     * Ghost 并发 HLS 下载（工作窃取模型）。任一异常上抛，调用方决定回退。
     * out 由调用方传 .tmp 路径；resumeState 支持断点续传（指纹不一致自动从头）；
     * onSegmentFailed(状态码) 每次分片最终失败回调（供上层做 token 过期检测）。
     */
    fun downloadFast(
        url: String,
        out: File,
        threads: Int,
        onProgress: (written: Long) -> Unit,
        isCanceled: () -> Boolean,
        resumeState: File? = null,
        onSegmentFailed: (Int) -> Unit = {},
    ) {
        val playlist = parse(url)
        DiagLog.i("GhostHls", "parse ok segments=${playlist.segments.size}")
        GhostHlsEngine(headers).download(playlist, out, threads, onProgress, isCanceled, resumeState, onSegmentFailed)
    }
}
