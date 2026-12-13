package com.github.avbox.osc.download.engine

import android.os.CancellationSignal
import com.github.avbox.osc.download.FmDownload
import com.github.avbox.osc.util.DiagLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 原有 FmDownload 内核（FongMi 下载器）的原样封装。
 * FmDownload.java 一行未改：探测合并进首个请求、并发分片、If-Range/ETag 校验、
 * 断点续传、Range 不支持时自动降级顺序下载——行为与锚点 42f57e92 完全等价。
 */
class FmEngine : DirectEngine {

    override val id = "fm"

    override suspend fun download(
        url: String,
        target: File,
        headers: Map<String, String>,
        threads: Int,
        onProgress: (done: Long, total: Long, speed: Long) -> Unit,
        stopped: () -> Boolean,
        canceled: () -> Boolean,
    ): EngineResult {
        target.parentFile?.mkdirs()
        val signal = CancellationSignal()
        val finished = AtomicBoolean(false)
        // 监视 stop/cancel：置位即取消 FmDownload（它自己保存分片元数据，下次续传）。
        val watcher = Thread {
            while (!finished.get() && !stopped() && !canceled()) {
                try {
                    Thread.sleep(200)
                } catch (_: InterruptedException) {
                    break
                }
            }
            if (stopped() || canceled()) {
                DiagLog.i(TAG, "watcher local-stop url=${url.take(60)} stopped=${stopped()} canceled=${canceled()}")
                signal.cancel()
            }
        }
        watcher.isDaemon = true
        watcher.start()
        try {
            val dl = FmDownload(url, target)
            dl.threads(threads)
            dl.headers(headers)
            var lastLogTs = 0L
            val ok: File? = withContext(Dispatchers.IO) {
                dl.get(signal, object : FmDownload.ProgressListener {
                    override fun onProgress(total: Long, bytes: Long, percent: Float) {
                        val now = System.currentTimeMillis()
                        if (now - lastLogTs > 2000) {
                            lastLogTs = now
                            DiagLog.i(TAG, "fm progress done=${bytes / 1e6}MB speed=${dl.getSpeed() / 1e6}MB/s threads=$threads")
                        }
                        onProgress(bytes, total, dl.getSpeed())
                    }
                })
            }
            return if (ok != null && ok.exists()) {
                EngineResult(true, ok, ok.length())
            } else {
                EngineResult(false, null, -1L, "download produced no file")
            }
        } finally {
            finished.set(true)
        }
        // 网络异常原样上抛：调度器的重试编排（降线程/断网重试）语义与锚点一致
    }

    companion object {
        private const val TAG = "Engine"
    }
}
