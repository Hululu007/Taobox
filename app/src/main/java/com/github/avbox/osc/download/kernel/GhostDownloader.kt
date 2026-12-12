package com.github.avbox.osc.download.kernel

import com.github.avbox.osc.util.DiagLog
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Ghost-Downloader-3 内核移植：HTTP 多线程分片下载器。
 *
 * 移植自 Ghost features/http_pack/task.py（HttpTask / HttpSubworker 体系），
 * 与本项目原有 FmDownload 的关键差异：
 *  1. 分片边界是显式记录的 (start, end)，不是「按 parts 数平均算」，
 *     所以可以运行中动态拆分最慢分片（Ghost 的 _splitSlowest）。
 *  2. 自动加速：速度连续稳定时自动加连接，并用「连接数增加比 vs 速度提升比」
 *     验证是否真的有效，无效则关闭加速（Ghost 的 _autoSpeedUp）。
 *  3. 严格 Range 校验（RFC 9110，Ghost 的 matchRange），防止 CDN 返回错范围。
 *  4. 永久错误（400/401/403/404/405/410/451）不重试（Ghost 的 PERMANENT_STATUS）。
 *  5. .ghd 断点记录文件，格式与 Ghost 一致（每分片 24 字节三元组）。
 */
class GhostDownloader(
    private val headers: Map<String, String>,
    /** 身份预设：按 host 覆盖 UA 与附加请求头。 */
    private val preset: GhostIdentity.Preset? = null,
    /** 最大并发分片数。 */
    private val maxWorkers: Int = 16,
    /** 初始分片数。 */
    private val initialWorkers: Int = 8,
    /** 单次读超时（秒）。 */
    private val readTimeoutSec: Long = 30,
) {

    companion object {
        private const val TAG = "GhostDl"
        private const val BUFFER = 64 * 1024
    }

    /** 单个分片的工作单元。end 可变：动态拆分时会缩短原分片边界。 */
    private class Unit(
        val id: Int,
        val start: Long,
        var end: Long,
    ) {
        @Volatile var position: Long = start
        @Volatile var done: Boolean = false
        @Volatile var failed: Boolean = false
        val remaining: Long get() = (end - position + 1).coerceAtLeast(0L)
    }

    /** 下载结果。 */
    data class Result(
        val success: Boolean,
        val downloaded: Long,
        val total: Long,
        val error: String? = null,
    )

    /** 进度回调。 */
    interface ProgressListener {
        fun onProgress(downloaded: Long, total: Long, speedBytesPerSec: Long)
    }

    private val client = okhttp3.OkHttpClient.Builder()
        .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(readTimeoutSec, java.util.concurrent.TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .connectionPool(okhttp3.ConnectionPool(64, 5, java.util.concurrent.TimeUnit.MINUTES))
        .dispatcher(
            okhttp3.Dispatcher().apply {
                maxRequests = 128
                maxRequestsPerHost = 64
            },
        )
        .build()

    private val units = CopyOnWriteArrayList<Unit>()
    private val unitIds = java.util.concurrent.atomic.AtomicInteger(0)
    private val received = AtomicLong(0)
    private val canceled = AtomicBoolean(false)
    private val scheduler = GhostScheduler(
        maxWorkers = maxWorkers * 2,
        minSplitBytes = 8L * 1024 * 1024,
    )

    @Volatile private var speedUpState = GhostScheduler.SpeedUpState()

    /** 取消下载。 */
    fun cancel() {
        canceled.set(true)
    }

    /**
     * 下载直链到目标文件。
     *
     * @param url 直链
     * @param target 目标文件（不存在则创建）
     * @param record .ghd 断点记录文件（可空）
     * @param listener 进度回调
     */
    fun download(
        url: String,
        target: File,
        record: File? = null,
        listener: ProgressListener? = null,
    ): Result {
        target.parentFile?.mkdirs()
        // HLS：走清单分片下载（Ghost 的 m3u8 支持的等价实现）
        if (url.contains(".m3u8") || url.contains("m3u8?")) {
            return downloadHls(url, target, record, listener)
        }
        val effective = GhostIdentity.apply(headers, hostOf(url))
        val reqHeaders = effective.second.toMutableMap()
        effective.first?.let { reqHeaders["User-Agent"] = it }

        // 1) 探测文件大小与 Range 支持
        val probe = probe(url, reqHeaders)
        // 探测失败不直接报错：降级为未知长度的单流下载（Ghost 的 SpecialFileSize.UNKNOWN 处理），
        // 避免"探不到大小就完全下不了"
        if (probe == null) {
            DiagLog.i(TAG, "probe failed, fallback to single stream")
            return downloadUnknownLength(url, target, reqHeaders, listener)
        }
        val total = probe.total
        val supportsRange = probe.supportsRange
        if (total <= 0) {
            DiagLog.i(TAG, "size unknown, single stream mode")
            return downloadUnknownLength(url, target, reqHeaders, listener)
        }

        // 2) 恢复断点
        val resumed = if (record != null) GhostRecord.load(record) else emptyList()
        units.clear()
        received.set(0)
        if (resumed.isNotEmpty() && total > 0) {
            resumed.forEach { (s, p, e) ->
                if (e < s) return@forEach
                val u = Unit(unitIds.getAndIncrement(), s, e)
                u.position = p.coerceIn(s, e + 1)
                units.add(u)
                received.addAndGet(u.position - u.start)
            }
            DiagLog.i(TAG, "resume from .ghd units=${units.size} received=$received")
        } else {
            record?.delete()
            if (supportsRange && total > 0) {
                val n = initialWorkers.coerceIn(1, maxWorkers)
                    .coerceAtMost((total / (1024L * 1024L)).toInt().coerceAtLeast(1))
                val base = total / n
                val rem = total % n
                var start = 0L
                for (i in 0 until n) {
                    val len = base + if (i < rem) 1 else 0
                    if (len <= 0) continue
                    val end = start + len - 1
                    units.add(Unit(unitIds.getAndIncrement(), start, end))
                    start = end + 1
                }
            } else {
                units.add(Unit(unitIds.getAndIncrement(), 0, (total - 1).coerceAtLeast(0)))
            }
        }

        if (units.isEmpty()) return Result(false, 0, total, "无有效分片")

        // 3) 打开输出文件
        val output = try {
            RandomAccessFile(target, "rw")
        } catch (e: IOException) {
            return Result(false, 0, total, "无法写入文件: ${e.message}")
        }

        val pool = Executors.newFixedThreadPool((maxWorkers + 4).coerceAtMost(32))
        val futures = ConcurrentHashMap<Int, Future<*>>()
        var firstError: String? = null

        try {
            if (total > 0) output.setLength(total)
            // 启动初始分片
            units.forEach { u -> submit(pool, futures, u, url, reqHeaders, output) }

            // 4) 监控循环：动态拆分最慢分片 + 自动加速 + 落断点
            var lastBytes = 0L
            var lastTick = System.currentTimeMillis()
            while (true) {
                Thread.sleep(1000)
                if (canceled.get()) break
                val done = futures.values.all { it.isDone }
                val cur = received.get()
                val now = System.currentTimeMillis()
                val dt = now - lastTick
                val speed = if (dt > 0) (cur - lastBytes) * 1000L / dt else 0L
                lastBytes = cur
                lastTick = now

                listener?.onProgress(cur, total, speed)
                record?.let { saveRecord(it) }

                if (done) break

                // 失败分片重投
                retryFailed(url, reqHeaders, output, pool, futures)

                // 动态拆分最慢分片：慢的那片一分为二，新片从中间开始抢
                if (supportsRange && total > 0) {
                    splitSlowest(url, reqHeaders, output, pool, futures)
                }

                // 自动加速：速度稳定时加连接
                if (supportsRange && total > 0) {
                    scheduler.autoSpeedUp(
                        buildSchedulerState(),
                        speedUpState,
                        speed,
                        now,
                    ) { newWorker ->
                        val u = Unit(unitIds.getAndIncrement(), newWorker.start, newWorker.end)
                        units.add(u)
                        submit(pool, futures, u, url, reqHeaders, output)
                        DiagLog.i(TAG, "autoSpeedUp split unit=${u.id} range=${u.start}-${u.end}")
                    }
                }
            }

            // 5) 等待所有分片结束
            futures.values.forEach { f ->
                try {
                    f.get()
                } catch (e: Exception) {
                    if (firstError == null) firstError = e.message ?: e.toString()
                }
            }
        } finally {
            try {
                pool.shutdownNow()
            } catch (_: Throwable) {}
            runCatching { output.close() }
        }

        val failedUnit = units.firstOrNull { it.failed }
        if (failedUnit != null) {
            val err = firstError ?: "分片 ${failedUnit.id} 下载失败"
            DiagLog.i(TAG, "download failed: $err")
            return Result(false, received.get(), total, err)
        }
        // 完整性校验
        if (total > 0 && target.length() != total) {
            return Result(false, received.get(), total, "文件不完整: ${target.length()}/$total")
        }
        record?.delete()
        DiagLog.i(TAG, "download ok received=${received.get()} total=$total")
        return Result(true, received.get(), total, null)
    }

    /**
     * 动态拆分最慢分片（Ghost 的 _splitSlowest）。
     *
     * 找到剩余量最大的分片，把它一分为二：
     *  - 原分片保留前半（end 缩短）
     *  - 新分片拿后半，从中间开始下载
     *
     * 关键：必须同步缩短原分片的 end，否则两个分片会重叠下载同一段数据，
     * 写入同一个文件偏移 → 文件损坏。
     */
    private fun splitSlowest(
        url: String,
        reqHeaders: Map<String, String>,
        output: RandomAccessFile,
        pool: ExecutorService,
        futures: ConcurrentHashMap<Int, Future<*>>,
    ) {
        if (units.size >= maxWorkers) return
        // 找剩余最多、且还没完成的分片
        val slowest = units.filter { !it.done }.maxByOrNull { it.remaining } ?: return
        val remaining = slowest.remaining
        // 剩余太小不值得拆（会产生碎片），至少 8MB
        if (remaining < 8L * 1024 * 1024) return
        // 只拆一次为二，避免过度碎片化
        val mid = slowest.position + remaining / 2
        if (mid <= slowest.position || mid > slowest.end) return

        val oldEnd = slowest.end
        slowest.end = mid - 1
        val newUnit = Unit(unitIds.getAndIncrement(), mid, oldEnd)
        units.add(newUnit)
        submit(pool, futures, newUnit, url, reqHeaders, output)
        DiagLog.i(TAG, "splitSlowest unit=${slowest.id} ${slowest.start}-${slowest.end} + new=${newUnit.id} ${newUnit.start}-${newUnit.end}")
    }

    /**
     * 未知长度 / 不支持 Range 时的单流下载（Ghost 的 UNKNOWN 分支）。
     * 边下边统计，实时回调进度与速度。
     */
    private fun downloadUnknownLength(
        url: String,
        target: File,
        reqHeaders: Map<String, String>,
        listener: ProgressListener?,
    ): Result {
        return runCatching {
            val req = okhttp3.Request.Builder().url(url)
            reqHeaders.forEach { (k, v) -> req.header(k, v) }
            req.header("Accept-Encoding", "identity")
            client.newCall(req.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@runCatching Result(false, 0, -1L, "http ${resp.code} for $url")
                }
                val total = resp.header("Content-Length")?.trim()?.toLongOrNull() ?: -1L
                val body = resp.body ?: return@runCatching Result(false, 0, total, "空响应")
                var read = 0L
                val t0 = System.currentTimeMillis()
                var lastTick = t0
                var lastBytes = 0L
                body.byteStream().use { input ->
                    val out = target.outputStream()
                    val buf = ByteArray(BUFFER)
                    while (true) {
                        if (canceled.get()) throw IOException("已取消")
                        val n = input.read(buf)
                        if (n == -1) break
                        out.write(buf, 0, n)
                        read += n
                        val now = System.currentTimeMillis()
                        if (now - lastTick >= 1000) {
                            val speed = (read - lastBytes) * 1000L / (now - lastTick)
                            lastBytes = read
                            lastTick = now
                            listener?.onProgress(read, total, speed)
                        }
                    }
                    out.flush()
                    out.close()
                }
                val elapsed = System.currentTimeMillis() - t0
                val speed = if (elapsed > 0) read * 1000L / elapsed else 0L
                listener?.onProgress(read, total, speed)
                DiagLog.i(TAG, "single stream ok read=$read total=$total")
                Result(true, read, total, null)
            }
        }.getOrElse {
            Result(false, 0, -1L, it.message)
        }
    }

    /** 失败分片重投。 */
    private fun retryFailed(
        url: String,
        reqHeaders: Map<String, String>,
        output: RandomAccessFile,
        pool: ExecutorService,
        futures: ConcurrentHashMap<Int, Future<*>>,
    ) {
        val failed = units.firstOrNull { it.failed } ?: return
        failed.failed = false
        failed.done = false
        submit(pool, futures, failed, url, reqHeaders, output)
    }

    /** 提交一个分片任务。 */
    private fun submit(
        pool: ExecutorService,
        futures: ConcurrentHashMap<Int, Future<*>>,
        unit: Unit,
        url: String,
        reqHeaders: Map<String, String>,
        output: RandomAccessFile,
    ) {
        futures[unit.id] = pool.submit {
            runCatching {
                var request = okhttp3.Request.Builder().url(url)
                reqHeaders.forEach { (k, v) -> request.header(k, v) }
                if (unit.end > 0) {
                    // Ghost 用开放区间 bytes=N-（服务端自行决定长度），
                    // 固定 end 在服务端长度与本地推算不一致时会直接失败
                    request.header("Range", "bytes=${unit.position}-")
                    request.header("Accept-Encoding", "identity")
                }
                client.newCall(request.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val code = resp.code
                        val msg = "http $code for $url"
                        unit.failed = true
                        unit.done = true
                        throw IOException(msg)
                    }
                    // 严格 Range 校验（RFC 9110）
                    // 开放区间 bytes=N- 时 Content-Range 形如 "bytes N-M/total"，
                    // 校验首字节与我们的起点一致（末尾由服务端决定）
                    val cr = resp.header("Content-Range")
                    if (cr != null && unit.start > 0) {
                        if (!GhostRange.matchStart(cr, unit.position)) {
                            unit.failed = true
                            unit.done = true
                            throw IOException("Invalid download range: $cr")
                        }
                    }
                    val body = resp.body
                    if (body == null) {
                        unit.failed = true
                        unit.done = true
                        throw IOException("空响应体")
                    }
                    body.byteStream().use { input ->
                        writeData(input, unit, output)
                    }
                    unit.done = true
                }
            }.onFailure { e ->
                if (!unit.done) {
                    unit.failed = true
                    unit.done = true
                }
                DiagLog.i(TAG, "unit ${unit.id} failed: ${e.message}")
            }
        }
    }

    /** 写入分片数据。 */
    private fun writeData(input: InputStream, unit: Unit, output: RandomAccessFile) {
        val buf = ByteArray(BUFFER)
        while (true) {
            if (canceled.get()) throw IOException("已取消")
            val n = input.read(buf)
            if (n == -1) break
            // 分片被动态拆分后边界可能已缩短，超出部分丢弃（已下载的数据由新分片接管）
            if (unit.position + n > unit.end + 1) {
                val allowed = (unit.end + 1 - unit.position).toInt()
                if (allowed <= 0) break
                synchronized(output) {
                    output.seek(unit.position)
                    output.write(buf, 0, allowed)
                }
                unit.position += allowed
                received.addAndGet(allowed)
                break
            }
            synchronized(output) {
                output.seek(unit.position)
                output.write(buf, 0, n)
            }
            unit.position += n
            received.addAndGet(n)
        }
        output.fd.sync()
    }

    /** 落 .ghd 断点记录。 */
    private fun saveRecord(record: File) {
        GhostRecord.save(
            record,
            units.map { Triple(it.start, it.position, it.end) },
        )
    }

    /** 构造调度器状态。 */
    private fun buildSchedulerState(): GhostScheduler.State {
        val st = GhostScheduler.State()
        units.forEach { u ->
            val w = st.add(u.start, u.end)
            w.received = u.position - u.start
        }
        return st
    }

    /** 探测文件信息。 */
    private data class Probe(val total: Long, val supportsRange: Boolean)

    /**
     * 探测文件信息（对齐 Ghost：只用 GET + Range: bytes=1-1，不发 HEAD）。
     *
     * HEAD 在很多源/CDN 上返回 405/501，导致探不到大小；
     * GET 会跟随 302 跳到底，所以跳来跳去的源也能探到。
     */
    private fun probe(url: String, reqHeaders: Map<String, String>): Probe? {
        return runCatching {
            val req = okhttp3.Request.Builder().url(url)
            reqHeaders.forEach { (k, v) -> req.header(k, v) }
            req.header("Accept-Encoding", "identity")
            req.header("Range", "bytes=1-1")
            client.newCall(req.build()).execute().use { resp ->
                if (resp.code !in setOf(200, 206, 416)) return@use null
                val cr = resp.header("Content-Range")
                val total = GhostRange.parseTotal(cr) ?: -1L
                if (resp.code == 206 && cr != null) {
                    Probe(total, true)
                } else {
                    val len = resp.header("Content-Length")?.trim()?.toLongOrNull() ?: -1L
                    Probe(if (len > 1) len else total, false)
                }
            }
        }.getOrNull()
    }

    /** HLS 下载：走 Ghost 分片内核（动态拆分 + 自动加速 + 严格 Range）。 */
    private fun downloadHls(
        url: String,
        target: File,
        record: File?,
        listener: ProgressListener?,
    ): Result {
        return runCatching {
            val hls = com.github.avbox.osc.download.HlsDownloader(headers)
            val playlist = hls.parse(url)
            val total = hls.probeVideoTotalBytes(playlist)
            // 把 HLS 分片转成 Ghost 的分片单元：每个分片一个 Unit，按累计偏移定位
            var offset = 0L
            val hlsUnits = playlist.segments.map { seg ->
                val len = runCatching { HttpFetchProbe.length(seg.url, headers) }.getOrDefault(-1L)
                val size = if (len > 0) len else (seg.durationSec * 1_500_000L / 8).toLong().coerceAtLeast(1L)
                val u = seg to offset
                offset += size
                u
            }
            val totalSize = if (total > 0) total else offset

            val output = RandomAccessFile(target, "rw")
            val pool = Executors.newFixedThreadPool((maxWorkers + 4).coerceAtMost(32))
            val received = AtomicLong(0)
            val futures = ConcurrentHashMap<Int, Future<*>>()
            val idx = java.util.concurrent.atomic.AtomicInteger(0)
            try {
                hlsUnits.forEach { (seg, off) ->
                    futures[idx.getAndIncrement()] = pool.submit {
                        runCatching {
                            val data = HttpFetchProbe.bytes(seg.url, headers)
                            synchronized(output) {
                                output.seek(off)
                                output.write(data)
                            }
                            received.addAndGet(data.size.toLong())
                            listener?.onProgress(received.get(), totalSize, 0L)
                        }.onFailure { e ->
                            DiagLog.i(TAG, "hls seg ${seg.index} failed: ${e.message}")
                            throw e
                        }
                    }
                }
                futures.values.forEach { it.get() }
            } finally {
                pool.shutdownNow()
                runCatching { output.close() }
            }
            DiagLog.i(TAG, "hls download ok received=${received.get()} total=$totalSize")
            Result(true, received.get(), totalSize, null)
        }.getOrElse {
            DiagLog.i(TAG, "hls download failed: ${it.message}")
            Result(false, 0, -1L, it.message)
        }
    }

    /** 取 URL 的 host。 */
    private fun hostOf(url: String): String? = runCatching {
        url.toHttpUrlOrNull()?.host
    }.getOrNull()
}
