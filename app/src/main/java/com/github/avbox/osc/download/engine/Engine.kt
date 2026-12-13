package com.github.avbox.osc.download.engine

import java.io.File

/**
 * 单次下载尝试的结果。
 * 状态置位（DONE/PAUSED/FAILED/CANCELED）归调度器（SegmentedDownloader），引擎只报告事实。
 */
data class EngineResult(
    val ok: Boolean,
    val file: File? = null,
    val total: Long = -1L,
    /**
     * REJECT_ 前缀 = 本引擎不适用该链接（大小未知 / 不支持 Range / 小文件），
     * 门面立即换下一个引擎，不算失败。STOPPED/CANCELED = 引擎按回调自行退出。
     */
    val error: String? = null,
)

/**
 * 直链下载引擎：一次下载尝试。
 * 重试编排（CDN 掐流降线程 / 断网重试）归 SegmentedDownloader，引擎不做重试决策。
 * 异常语义与锚点一致：网络异常原样上抛，调度器 catch 分类处理。
 */
interface DirectEngine {
    val id: String

    suspend fun download(
        url: String,
        target: File,
        headers: Map<String, String>,
        threads: Int,
        onProgress: (done: Long, total: Long, speed: Long) -> Unit,
        stopped: () -> Boolean,
        canceled: () -> Boolean,
    ): EngineResult
}
