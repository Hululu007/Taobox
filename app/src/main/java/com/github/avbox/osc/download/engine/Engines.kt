package com.github.avbox.osc.download.engine

import java.io.File

/**
 * 下载引擎门面：调度器（SegmentedDownloader）只调这里，不直接依赖具体内核。
 *
 * Ghost 直链内核已移除（实测吞吐与稳定性均不如原内核）：链固定为 FmEngine，
 * runDirect 保持原签名（调度器调用点零改动），行为 = 锚点 42f57e92 的 fm 路径。
 */
object Engines {

    fun hls(headers: Map<String, String>): HlsEngine = HlsEngine(headers)

    fun directChain(): List<DirectEngine> = listOf(FmEngine())

    /**
     * 顺序执行直链引擎链（当前恒为单引擎 fm）。异常原样上抛——
     * 调度器的重试编排语义与锚点一致。
     */
    suspend fun runDirect(
        url: String,
        target: File,
        headers: Map<String, String>,
        threads: Int,
        onProgress: (done: Long, total: Long, speed: Long) -> Unit,
        stopped: () -> Boolean,
        canceled: () -> Boolean,
    ): EngineResult {
        val engine = directChain().first()
        return engine.download(url, target, headers, threads, onProgress, stopped, canceled)
    }
}
