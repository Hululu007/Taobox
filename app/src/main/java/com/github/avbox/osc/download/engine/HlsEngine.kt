package com.github.avbox.osc.download.engine

import com.github.avbox.osc.download.HlsPlaylist
import com.github.avbox.osc.download.HlsDownloader
import java.io.File

/**
 * HLS 引擎门面：HlsDownloader（主线程按序写盘，久经考验）。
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
}
