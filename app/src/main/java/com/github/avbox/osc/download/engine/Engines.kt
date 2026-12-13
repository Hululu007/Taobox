package com.github.avbox.osc.download.engine

import com.github.avbox.osc.util.DiagLog
import com.github.avbox.osc.util.KV
import com.github.avbox.osc.util.KVKeys
import java.io.File

/**
 * 下载引擎门面：调度器（SegmentedDownloader / OfflineStore）只调这里，不直接依赖具体内核。
 *
 * 直链引擎链按设置 download_engine（auto / fm / ghost）给出有序引擎：
 *  - auto：ghost 在链头先试（不适用/失败自动回退），fm 永远兜底
 *  - fm：只走原内核（行为与锚点 42f57e92 完全一致）
 *  - ghost：ghost 先试，fm 兜底（同 auto 序）
 *
 * REJECT_* = 引擎自判不适用，静默换下一个；真异常 = 上抛（最后一个引擎 fm 的异常
 * 保持锚点语义，由调度器重试编排分类处理）。
 */
object Engines {

    fun hls(headers: Map<String, String>): HlsEngine = HlsEngine(headers)

    fun directChain(): List<DirectEngine> =
        when (KV.get(KVKeys.DOWNLOAD_ENGINE, KVKeys.DOWNLOAD_ENGINE_DEFAULT)) {
            "fm" -> listOf(FmEngine())
            else -> listOf(GhostEngine(), FmEngine())
        }

    /**
     * 顺序执行直链引擎链。
     * REJECT 换下一个；ghost 失败时清理它的分片半成品后换下一个；
     * 最后一个引擎（fm）异常原样上抛——调度器的重试编排语义与锚点一致。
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
        var lastReject: String? = null
        val chain = directChain()
        for ((i, engine) in chain.withIndex()) {
            val isLast = i == chain.size - 1
            try {
                val r = engine.download(url, target, headers, threads, onProgress, stopped, canceled)
                if (r.ok) return r
                // 用户停止/取消：调度器按标志置 PAUSED/CANCELED，不回退（fm 也会被立即取消）
                if (stopped() || canceled()) return r
                if (r.error != null && r.error.startsWith("REJECT") && !isLast) {
                    lastReject = "${engine.id}: ${r.error}"
                    DiagLog.i(TAG, "engine ${engine.id} reject (${r.error}) -> next")
                    continue
                }
                if (!isLast) {
                    // ghost 真失败（重试耗尽/合并失败）也回退 fm：保证"能下完"优先
                    DiagLog.i(TAG, "engine ${engine.id} error=${r.error} -> fallback fm")
                    GhostEngine.cleanup(target)
                    continue
                }
                DiagLog.i(TAG, "engine ${engine.id} final error=${r.error}")
                return r
            } catch (t: Throwable) {
                if (canceled() || stopped()) throw t
                if (isLast) throw t
                DiagLog.i(TAG, "engine ${engine.id} failed: ${t.message?.take(100)} -> fallback fm")
                GhostEngine.cleanup(target)
                continue
            }
        }
        return EngineResult(false, null, -1L, lastReject ?: "no engine")
    }

    companion object {
        private const val TAG = "Engines"
    }
}
