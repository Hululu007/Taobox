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
     * out 直接写目标路径；ghost 版暂不支持 resumeState 断点。
     */
    fun downloadFast(
        url: String,
        out: File,
        threads: Int,
        onProgress: (written: Long) -> Unit,
        isCanceled: () -> Boolean,
    ) {
        val playlist = parseWithRedirectBase(url)
        DiagLog.i("GhostHls", "parse ok segments=${playlist.segments.size}")
        GhostHlsEngine(headers).download(playlist, out, threads, onProgress, isCanceled)
    }
}
