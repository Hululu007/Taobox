package com.github.avbox.osc.download.engine

import com.github.avbox.osc.download.HlsDownloader
import com.github.avbox.osc.download.HlsPlaylist
import com.github.avbox.osc.download.HttpFetch
import com.github.avbox.osc.util.DiagLog
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Ghost 并发 HLS 引擎：清单解析复用 HlsDownloader（302 加固），分片下载按 Ghost
 * 工作窃取模型——N 并发抢队列，快连接自动多干活；AES-128 解密复用 HlsDownloader 逻辑。
 * 与 HlsDownloader.download 的差异：原实现主线程按序写盘（TS 必须有序），并发窗口固定；
 * 本引擎并发度对齐直链线程设置，失败分片重投 3 轮，速度上报给任务状态。
 *
 * 适用性自查：解析失败（非清单/网络）REJECT 回退调用方的 HLS 路径。
 */
class GhostHlsEngine(private val headers: Map<String, String>) {

    companion object {
        private const val TAG = "GhostHls"
        private const val MAX_RETRIES = 3
    }

    /** 分片结果：字节或失败标记。 */
    private class Piece(
        val index: Int,
        val url: String,
        val keyLine: String?,
    ) {
        @Volatile var retries = 0
        @Volatile var failed = false
    }

    private val keyCache = ConcurrentHashMap<String, ByteArray>()

    private fun fetchKey(keyLine: String): ByteArray? {
        val keyUrl = Regex("URI=\"([^\"]+)\"").find(keyLine)?.groupValues?.get(1)
            ?: return null
        return keyCache.getOrPut(keyUrl) {
            HttpFetch.bytes(keyUrl, headers)
        }
    }

    private fun decrypt(data: ByteArray, keyLine: String?, index: Int): ByteArray {
        if (keyLine == null || !keyLine.contains("AES-128", true)) return data
        val key = fetchKey(keyLine) ?: return data
        val ivHex = Regex("IV=0x([0-9a-fA-F]+)").find(keyLine)?.groupValues?.get(1)
        val iv = if (ivHex != null) hexToBytes(ivHex) else defaultIv(index)
        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(javax.crypto.Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    private fun defaultIv(index: Int): ByteArray {
        val buf = ByteArray(16)
        for (i in 0 until 8) buf[15 - i] = (index ushr (8 * i)).toByte()
        return buf
    }

    private fun hexToBytes(hex: String): ByteArray {
        val v = hex.takeLast(32)
        return ByteArray(v.length / 2) { i ->
            ((Character.digit(v[i * 2], 16) shl 4) + Character.digit(v[i * 2 + 1], 16)).toByte()
        }
    }

    /**
     * 下载清单到 out（TS 流按序写盘）。
     * 断点续传：resumeState 记录 总数|清单指纹|连续完成数|字节数（格式对齐老内核），
     * 恢复时指纹一致才续（清单变了=签名过期，自动从头）。
     * onSegmentFailed(状态码)：分片重试耗尽的最终失败回调（token 过期检测用）。
     * REJECT 语义：解析失败抛 IllegalStateException（调用方回退）。
     */
    fun download(
        playlist: HlsPlaylist,
        out: File,
        threads: Int,
        onProgress: (written: Long) -> Unit,
        isCanceled: () -> Boolean,
        resumeState: File? = null,
        onSegmentFailed: (Int) -> Unit = {},
    ) {
        val segments = playlist.segments
        if (segments.isEmpty()) throw IllegalStateException("empty playlist")
        out.parentFile?.mkdirs()

        // ---- 恢复判定：指纹一致且 out 半成品存在 → 从连续完成数继续；否则从头 ----
        var startIdx = 0
        var resumedBytes = 0L
        if (resumeState != null && out.exists() && out.length() > 0) {
            val saved = runCatching { resumeState.readText() }.getOrDefault("")
            val parts = saved.split('|')
            val fp = fingerprintOf(playlist)
            if (parts.size == 4 && parts[0] == segments.size.toString() && parts[1] == fp) {
                val savedIdx = parts[2].toIntOrNull() ?: 0
                val savedBytes = parts[3].toLongOrNull() ?: 0L
                // 盘上字节数必须与记录一致（写盘按序，中断点是完整分片边界）
                if (savedIdx in 1 until segments.size && savedBytes == out.length()) {
                    startIdx = savedIdx
                    resumedBytes = savedBytes
                    DiagLog.i(TAG, "resume from idx=$startIdx bytes=$resumedBytes")
                } else {
                    DiagLog.i(TAG, "resume mismatch bytes=${out.length()}/$savedBytes idx=$savedIdx, restart")
                }
            } else {
                DiagLog.i(TAG, "resume fingerprint mismatch, restart")
            }
        }
        if (startIdx == 0) runCatching { out.delete() }

        val concurrency = threads.coerceIn(2, 16).coerceAtMost(segments.size)
        // 只把未完成分片放进队列（已完成部分直接继承）
        val pieces = segments.drop(startIdx).map { Piece(it.index, it.url, it.keyLine) }
        val queue = java.util.concurrent.ConcurrentLinkedQueue<Piece>().apply { addAll(pieces) }
        val bytesAt = AtomicLong(resumedBytes)
        val written = AtomicLong(resumedBytes)
        val stop = AtomicBoolean(false)

        // 主线程按序写盘（TS 有序）：已就绪分片落盘，未就绪等待
        val ready = java.util.concurrent.ConcurrentHashMap<Int, ByteArray>()
        val pool = Executors.newFixedThreadPool(concurrency)
        val solved = java.util.concurrent.ConcurrentHashMap<Int, java.util.concurrent.CompletableFuture<Boolean>>()
        try {
            repeat(concurrency) {
                pool.submit {
                    while (!stop.get() && !isCanceled()) {
                        val p = queue.poll() ?: break
                        val fut = java.util.concurrent.CompletableFuture<Boolean>()
                        solved[p.index] = fut
                        var ok = false
                        while (!ok && p.retries < MAX_RETRIES && !isCanceled()) {
                            try {
                                // 背压：按序写盘消费不过来时（快 worker 攒片），等写盘消化再下，
                                // 否则大清单（1533 片）会把分片字节数组堆爆内存
                                while (ready.size >= concurrency * 2 && !isCanceled()) {
                                    Thread.sleep(50)
                                }
                                val data = HttpFetch.bytes(p.url, headers)
                                val dec = decrypt(data, p.keyLine, p.index)
                                ready.put(p.index, dec)
                                bytesAt.addAndGet(dec.size.toLong())
                                ok = true
                            } catch (t: Throwable) {
                                p.retries++
                                if (p.retries >= MAX_RETRIES) {
                                    DiagLog.i(TAG, "seg ${p.index} failed after ${p.retries} retries: ${t.message?.take(80)}")
                                    p.failed = true
                                    // 提取 HTTP 状态码回调上层（token 过期检测：404/410 海啸）
                                    val code = Regex("http (\\d{3})").find(t.message ?: "")?.groupValues?.get(1)?.toIntOrNull()
                                    if (code != null) runCatching { onSegmentFailed(code) }
                                }
                            }
                        }
                        fut.complete(true)
                    }
                }
            }

            // 写盘循环：按 index 顺序阻塞等分片就绪。
            // 注意 race：写盘循环启动可能先于 worker 注册 solved[p.index]，
            // fut==null 时轮询等待（remove 非阻塞会秒遍历完 → "produced no file" 秒回退）
            for (p in pieces) {
                if (isCanceled() || stop.get()) break
                var fut = solved[p.index]
                while (fut == null && !isCanceled() && !stop.get()) {
                    Thread.sleep(20)
                    fut = solved[p.index]
                }
                if (fut != null) {
                    try {
                        // 分片重试最长 3×(读超时) 级别；上限 120s 防死等
                        fut.get(120, TimeUnit.SECONDS)
                    } catch (_: Exception) {
                    }
                }
                val data = ready.remove(p.index)
                if (data == null) {
                    if (p.failed) {
                        // 缺片：补 0 填充保持 TS 字节流位置对齐（对齐原实现"缺片花屏可播"行为）
                        DiagLog.i(TAG, "missing seg ${p.index}, pad zeros")
                        val pad = ByteArray(188 * 10)
                        out.appendBytes(pad)
                        written.addAndGet(pad.size.toLong())
                        onProgress(written.get())
                    }
                    continue
                }
                if (data.isNotEmpty()) {
                    out.appendBytes(data)
                    written.addAndGet(data.size.toLong())
                }
                // 断点状态每片落盘：连续完成数 = p.index+1（按序写盘保证边界对齐）
                if (resumeState != null) {
                    runCatching {
                        resumeState.writeText("${segments.size}|${fingerprintOf(playlist)}|${p.index + 1}|${written.get()}")
                    }
                }
                onProgress(written.get())
            }
        } finally {
            stop.set(true)
            pool.shutdownNow()
        }
        val failedCount = pieces.count { it.failed }
        if (failedCount > 0) {
            DiagLog.i(TAG, "completed with $failedCount/${pieces.size} segments failed")
        }
    }

    /** 清单指纹：分片数 + 首片 URL（对齐老内核语义；签名清单解析不同即不同指纹）。 */
    /**
     * 清单指纹：分片数 + 首片 URL 的稳定部分（scheme://host/path，忽略 query/token）。
     * token 型清单（svip /redirect/<token>）重解析后 token 全变但分片序一致，
     * 用稳定键才能续传；分片数不同（不同清晰度/线路）指纹必不同，自动从头。
     */
    private fun fingerprintOf(playlist: HlsPlaylist): String {
        val first = playlist.segments.first().url
        val stable = runCatching {
            val u = java.net.URL(first)
            "${u.protocol}://${u.host}${u.path}"
        }.getOrDefault(first.substringBefore('?'))
        return java.security.MessageDigest.getInstance("MD5")
            .digest((playlist.segments.size.toString() + "|" + stable).toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(16)
    }

    /** 解析（302 加固），并把相对 key URI 在解析阶段转绝对（fetchKey 只认绝对地址）。 */
    fun parse(url: String): HlsPlaylist {
        val pl = HlsDownloader(headers).parseWithRedirectBase(url)
        val base = runCatching { java.net.URL(url) }.getOrNull()
        if (base == null) return pl
        val fixed = pl.segments.map { seg ->
            val kl = seg.keyLine ?: return@map seg
            val uri = Regex("URI=\"([^\"]+)\"").find(kl)?.groupValues?.get(1)
            if (uri == null || uri.startsWith("http")) return@map seg
            val abs = runCatching { java.net.URL(base, uri).toString() }.getOrNull() ?: uri
            seg.copy(keyLine = kl.replaceFirst("URI=\"$uri\"", "URI=\"$abs\""))
        }
        return pl.copy(segments = fixed)
    }
}
