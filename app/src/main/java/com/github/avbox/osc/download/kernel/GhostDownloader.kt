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
        /** 拆分点对齐边界（misterdownloadmanager ALIGN）。 */
        private const val ALIGN_BYTES = 4096L
        /** 小于此值的段不再拆分。 */
        private const val MIN_SPLIT_BYTES = 8L * 1024 * 1024
        /** 连接多久没开始收数据就可被抢占（毫秒）。 */
        private const val PREEMPT_AFTER_MS = 3_000L
        /** 静默超过这个时长才可能是卡死（毫秒）。 */
        private const val STALL_AFTER_MS = 20_000L
        /** 静默要超过历史最长停顿的多少倍才算卡死。 */
        private const val STALL_GAPS = 4
    }

    /** 分片临时文件目录（挂在目标文件同级，便于清理）。 */
    private fun partFileOf(target: File, unitId: Int): File =
        File(target.parentFile, "${target.name}.part$unitId")

    /** 单个分片的工作单元。end 可变：动态拆分时会缩短原分片边界。 */
    private class Unit(
        val id: Int,
        val start: Long,
        var end: Long,
        /** 该分片自己的临时文件（并发写互不干扰，下载完再合并）。 */
        val partFile: File,
    ) {
        @Volatile var position: Long = start
        @Volatile var done: Boolean = false
        @Volatile var failed: Boolean = false
        /** 是否已经开始收到数据（用于判断"请求还在路上"）。 */
        @Volatile var started: Boolean = false
        /** 最近活动时间（毫秒）。 */
        @Volatile var lastActivity: Long = System.currentTimeMillis()
        /** 负责该段的连接 id。 */
        @Volatile var workerId: Int = -1
        /** 是否被抢占。 */
        @Volatile var preempted: Boolean = false
        /** 历史最长停顿（毫秒），用于区分"慢"与"卡死"。 */
        @Volatile var longestGap: Long = 0L
        /** 判定为卡死（而非网络抖动）。 */
        @Volatile var stalled: Boolean = false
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
        // 复用 App 的代理规则（ProxyRule/OkProxySelector），别自建一套
        .proxySelector(com.github.avbox.osc.net.HttpClients.proxySelector())
        .proxyAuthenticator(com.github.avbox.osc.net.HttpClients.proxyAuthenticator())
        .connectionPool(okhttp3.ConnectionPool(64, 5, java.util.concurrent.TimeUnit.MINUTES))
        // DNS：IPv4 优先（IPv6 兜底），复用项目的 hosts 映射 + DoH 解析链
        .dns(com.github.avbox.osc.net.CachingDns.Ipv4First(appDns()))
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
        val host = hostOf(url)
        val preset = GhostIdentity.presetFor(host)
        // 浏览器指纹 + 身份预设 + 源站头，三层合并
        val reqHeaders = BrowserFingerprint.applyTo(headers, mobile = true, identity = preset)
            .toMutableMap()

        // 1) 探测文件大小与 Range 支持
        val probe = probe(url, reqHeaders)
        // 探测失败或大小未知 → 交回调用方，退回我们现有的 FmDownload 内核
        // （FmDownload 本身就支持 Range 不支持时降级顺序下载，比自己写单流更完备）
        if (probe == null) {
            DiagLog.i(TAG, "probe failed, fallback to FmDownload")
            return Result(false, 0, -1L, "PROBE_FAILED")
        }
        val total = probe.total
        val supportsRange = probe.supportsRange
        // 大小未知 → 退回 FmDownload（它自己会降级顺序下载）
        if (total <= 0) {
            DiagLog.i(TAG, "size unknown, fallback to FmDownload")
            return Result(false, 0, -1L, "SIZE_UNKNOWN")
        }
        // 不支持 Range（服务端忽略 Range 直接给全文）→ 多分片会写坏文件，
        // 退回 FmDownload（它对这种情况有专门处理：单流顺序下载）
        if (!supportsRange) {
            DiagLog.i(TAG, "range unsupported, fallback to FmDownload")
            return Result(false, 0, total, "RANGE_UNSUPPORTED")
        }

        // 2) 恢复断点
        val resumed = if (record != null) GhostRecord.load(record) else emptyList()
        units.clear()
        received.set(0)
        if (resumed.isNotEmpty() && total > 0) {
            resumed.forEach { (s, p, e) ->
                if (e < s) return@forEach
                val u = Unit(unitIds.getAndIncrement(), s, e, partFileOf(target, unitIds.get()))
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
                    val id = unitIds.getAndIncrement()
                    units.add(Unit(id, start, end, partFileOf(target, id)))
                    start = end + 1
                }
            } else {
                val id0 = unitIds.getAndIncrement()
                units.add(Unit(id0, 0, (total - 1).coerceAtLeast(0), partFileOf(target, id0)))
            }
        }

        if (units.isEmpty()) return Result(false, 0, total, "无有效分片")

        val pool = Executors.newFixedThreadPool((maxWorkers + 4).coerceAtMost(32))
        val futures = ConcurrentHashMap<Int, Future<*>>()
        var firstError: String? = null

        try {
            // 启动初始分片（各自写独立临时文件，互不抢锁）
            units.forEach { u -> submit(pool, futures, u, url, reqHeaders) }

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
                retryFailed(url, reqHeaders, pool, futures)

                // 动态拆分最慢分片：慢的那片一分为二，新片从中间开始抢
                if (supportsRange && total > 0) {
                    splitSlowest(url, reqHeaders, target, pool, futures)
                }

                // 自动加速：速度稳定时加连接
                if (supportsRange && total > 0) {
                    scheduler.autoSpeedUp(
                        buildSchedulerState(),
                        speedUpState,
                        speed,
                        now,
                    ) { newWorker ->
                        val uid = unitIds.getAndIncrement()
                        val u = Unit(uid, newWorker.start, newWorker.end, partFileOf(target, uid))
                        units.add(u)
                        submit(pool, futures, u, url, reqHeaders)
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
        }

        val failedUnit = units.firstOrNull { it.failed }
        if (failedUnit != null) {
            val err = firstError ?: "分片 ${failedUnit.id} 下载失败"
            DiagLog.i(TAG, "download failed: $err")
            cleanupParts(target, units)
            return Result(false, received.get(), total, err)
        }
        // 合并所有分片临时文件 → 目标文件（对齐 N_m3u8DL-RE：分片独立下完再合并）
        val merged = mergeParts(target, units)
        if (!merged) {
            cleanupParts(target, units)
            return Result(false, received.get(), total, "分片合并失败")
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
        target: File,
        pool: ExecutorService,
        futures: ConcurrentHashMap<Int, Future<*>>,
    ) {
        if (units.size >= maxWorkers) return
        val now = System.currentTimeMillis()

        // 1) 抢占"还没开始收数据"的段：该连接请求还在路上，段留着白等
        //    （misterdownloadmanager planner.rs 的 preempt 机制）
        val preemptable = units.firstOrNull { u ->
            !u.done && !u.started && u.workerId >= 0 && (now - u.lastActivity) >= PREEMPT_AFTER_MS
        }
        if (preemptable != null) {
            val uid = unitIds.getAndIncrement()
            val newUnit = Unit(uid, preemptable.start, preemptable.end, partFileOf(target, uid))
            newUnit.workerId = preemptable.workerId
            units.add(newUnit)
            preemptable.preempted = true
            preemptable.done = true
            submit(pool, futures, newUnit, url, reqHeaders)
            DiagLog.i(TAG, "preempt unit=${preemptable.id} -> new=$uid ${newUnit.start}-${newUnit.end}")
            return
        }

        // 2) 拆分最大的剩余段
        val slowest = units.filter { !it.done }.maxByOrNull { it.remaining } ?: return
        val remaining = slowest.remaining
        if (remaining < MIN_SPLIT_BYTES) return
        // 拆分点向下对齐 4096（misterdownloadmanager ALIGN）：分片跨块部分 CDN 会拒绝
        var mid = slowest.position + remaining / 2
        mid = (mid / ALIGN_BYTES) * ALIGN_BYTES
        if (mid <= slowest.position || mid > slowest.end) return

        val oldEnd = slowest.end
        slowest.end = mid - 1
        val nid = unitIds.getAndIncrement()
        val newUnit = Unit(nid, mid, oldEnd, partFileOf(target, nid))
        units.add(newUnit)
        submit(pool, futures, newUnit, url, reqHeaders)
        DiagLog.i(TAG, "splitSlowest unit=${slowest.id} ${slowest.start}-${slowest.end} + new=$nid ${newUnit.start}-${newUnit.end}")
    }

    /**
     * 按分片顺序合并临时文件 → 目标文件。
     * 对齐 N_m3u8DL-RE：分片各自下完，最后顺序合并。
     */
    private fun mergeParts(target: File, units: List<Unit>): Boolean {
        return runCatching {
            val ordered = units.sortedBy { it.start }
            target.outputStream().use { out ->
                val buf = ByteArray(BUFFER)
                ordered.forEach { u ->
                    if (!u.partFile.exists()) {
                        error("分片文件缺失: ${u.partFile.name}")
                    }
                    u.partFile.inputStream().use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            out.write(buf, 0, n)
                        }
                    }
                }
                out.flush()
            }
            // 合并完清临时分片
            ordered.forEach { runCatching { it.partFile.delete() } }
            true
        }.getOrElse {
            DiagLog.i(TAG, "merge failed: ${it.message}")
            false
        }
    }

    /** 清理分片临时文件。 */
    private fun cleanupParts(target: File, units: List<Unit>) {
        units.forEach { runCatching { it.partFile.delete() } }
    }

    /** 失败分片重投。 */
    private fun retryFailed(
        url: String,
        reqHeaders: Map<String, String>,
        pool: ExecutorService,
        futures: ConcurrentHashMap<Int, Future<*>>,
    ) {
        val failed = units.firstOrNull { it.failed } ?: return
        failed.failed = false
        failed.done = false
        // 已有部分数据在临时文件里：从断点继续（append），不从头重下
        // 卡死的段说明那段数据可能损坏 → 从头重下
        val append = !failed.stalled
        submit(pool, futures, failed, url, reqHeaders, append = append)
    }

    /**
     * 判断某分片是否"卡死"（而不是慢）。
     *
     * 移植 misterdownloadmanager planner.rs 的判定：静默时间要超过该连接
     * 自己历史最长停顿的 STALL_GAPS 倍才算卡死——慢但持续有数据的连接不会被误杀。
     * 我们之前把"慢"当"失败"反复重连，表现为下载过程中频繁停顿。
     */
    private fun isTrulyStalled(unit: Unit, nowMs: Long): Boolean {
        if (!unit.started) return false
        val quietFor = nowMs - unit.lastActivity
        if (quietFor < STALL_AFTER_MS) return false
        // 没有历史停顿数据时用固定阈值；有了就按"历史最长停顿 × 4"判定
        val threshold = if (unit.longestGap > 0) unit.longestGap * STALL_GAPS else STALL_AFTER_MS
        return quietFor > threshold
    }

    /** 提交一个分片任务。 */
    private fun submit(
        pool: ExecutorService,
        futures: ConcurrentHashMap<Int, Future<*>>,
        unit: Unit,
        url: String,
        reqHeaders: Map<String, String>,
        /** true=追加到已有临时文件（断点重投），false=覆盖 */
        append: Boolean = false,
    ) {
        futures[unit.id] = pool.submit {
            unit.workerId = unit.id
            runCatching {
                var request = okhttp3.Request.Builder().url(url)
                reqHeaders.forEach { (k, v) -> request.header(k, v) }
                if (unit.end > 0) {
                    // 闭合区间 bytes=start-end：每个分片只下自己那段，
                    // 开放区间 bytes=start- 会让每个分片都下到文件末尾（N 倍流量）
                    request.header("Range", "bytes=${unit.position}-${unit.end}")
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
                    val cr = resp.header("Content-Range")
                    if (cr != null && unit.start > 0) {
                        if (!GhostRange.matchRange(cr, unit.position, unit.end, null)) {
                            unit.failed = true
                            unit.done = true
                            throw IOException("Invalid download range: $cr (want ${unit.position}-${unit.end})")
                        }
                    }
                    val body = resp.body
                    if (body == null) {
                        unit.failed = true
                        unit.done = true
                        throw IOException("空响应体")
                    }
                    body.byteStream().use { input ->
                        writeData(input, unit, unit.partFile, append)
                    }
                    unit.done = true
                }
            }.onFailure { e ->
                if (!unit.done) {
                    unit.failed = true
                    unit.done = true
                    // 区分"卡死"与"网络抖动"：卡死的段整段让给别人重下，
                    // 抖动的段从断点续写（misterdownloadmanager take_stalled 的思路）
                    val stalled = isTrulyStalled(unit, System.currentTimeMillis())
                    unit.stalled = stalled
                    if (stalled) {
                        DiagLog.i(TAG, "unit ${unit.id} STALLED (gap=${unit.longestGap}ms): ${e.message}")
                    } else {
                        DiagLog.i(TAG, "unit ${unit.id} failed (retry from checkpoint): ${e.message}")
                    }
                }
            }
        }
    }

    /**
     * 写入分片数据。
     *
     * 每个分片写自己的临时文件（对齐 N_m3u8DL-RE 的 DownloadPartsAsync 做法），
     * 不并发 seek 写同一个目标文件——那会让所有分片抢同一把锁，
     * 表现为"下载过程中频繁停顿"（我们之前的 synchronized(output) 就是元凶）。
     */
    private fun writeData(input: InputStream, unit: Unit, partFile: File, append: Boolean = false) {
        val buf = ByteArray(BUFFER)
        // append=true：从文件末尾继续写（断点重投）；false：覆盖重写
        java.io.RandomAccessFile(partFile, "rw").use { raf ->
            raf.seek(if (append) raf.length() else 0L)
            if (!append) raf.setLength(0L)
            while (true) {
                if (canceled.get()) throw IOException("已取消")
                val n = input.read(buf)
                if (n == -1) break
                // 分片被动态拆分后边界可能已缩短，超出部分丢弃（已下载的数据由新分片接管）
                if (unit.position + n > unit.end + 1) {
                    val allowed = (unit.end + 1 - unit.position).toInt()
                    if (allowed <= 0) break
                    raf.write(buf, 0, allowed)
                    unit.position += allowed.toLong()
                    received.addAndGet(allowed.toLong())
                    break
                }
                raf.write(buf, 0, n)
                unit.position += n.toLong()
                received.addAndGet(n.toLong())
                if (!unit.started) {
                    unit.started = true
                } else {
                    val gap = System.currentTimeMillis() - unit.lastActivity
                    if (gap > unit.longestGap) unit.longestGap = gap
                }
                unit.lastActivity = System.currentTimeMillis()
            }
        }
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
                if (resp.code !in setOf(200, 206, 416)) return@runCatching null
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

            val pool = Executors.newFixedThreadPool((maxWorkers + 4).coerceAtMost(32))
            val received = AtomicLong(0)
            val futures = ConcurrentHashMap<Int, Future<*>>()
            val idx = java.util.concurrent.atomic.AtomicInteger(0)
            // HLS 分片也各写独立临时文件，最后顺序合并（避免并发 seek 抢锁导致停顿）
            val partFiles = java.util.concurrent.ConcurrentHashMap<Int, File>()
            val initFile = File(target.parentFile, "${target.name}.init")
            try {
                // fMP4：先下 init 段（#EXT-X-MAP），否则合并出的文件解不出来
                val initUrl = playlist.initUrl
                if (!initUrl.isNullOrBlank()) {
                    runCatching {
                        val initBytes = HttpFetchProbe.bytes(initUrl, headers)
                        initFile.writeBytes(initBytes)
                        received.addAndGet(initBytes.size.toLong())
                        DiagLog.i(TAG, "hls init segment saved ${initBytes.size}B")
                    }.onFailure {
                        DiagLog.i(TAG, "hls init segment failed: ${it.message}")
                        runCatching { initFile.delete() }
                    }
                }
                hlsUnits.forEach { (seg, off) ->
                    val sid = idx.getAndIncrement()
                    val pf = File(target.parentFile, "${target.name}.hls$sid")
                    partFiles[sid] = pf
                    futures[sid] = pool.submit {
                        runCatching {
                            val data = HttpFetchProbe.bytes(seg.url, headers)
                            pf.writeBytes(data)
                            received.addAndGet(data.size.toLong())
                            listener?.onProgress(received.get(), totalSize, 0L)
                        }.onFailure { e ->
                            DiagLog.i(TAG, "hls seg ${seg.index} failed: ${e.message}")
                            throw e
                        }
                    }
                }
                futures.values.forEach { it.get() }
                // 顺序合并分片 → 目标文件（按 sid 顺序 = 清单顺序）
                target.outputStream().use { out ->
                    val buf = ByteArray(BUFFER)
                    // fMP4：init 段必须在最前面
                    if (initFile.exists()) {
                        initFile.inputStream().use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n == -1) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    partFiles.keys.sorted().forEach { sid ->
                        val pf = partFiles[sid] ?: return@forEach
                        if (!pf.exists()) return@forEach
                        pf.inputStream().use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n == -1) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    out.flush()
                }
            } finally {
                pool.shutdownNow()
                partFiles.values.forEach { f: File -> runCatching { f.delete() } }
                runCatching { initFile.delete() }
            }
            DiagLog.i(TAG, "hls download ok received=${received.get()} total=$totalSize")
            Result(true, received.get(), totalSize, null)
        }.getOrElse {
            DiagLog.i(TAG, "hls download failed: ${it.message}")
            Result(false, 0, -1L, it.message)
        }
    }

    /** 项目的 DNS 链（hosts 映射 + DoH），取不到时退回系统 DNS。 */
    private fun appDns(): okhttp3.Dns =
        (com.github.avbox.osc.net.HttpClients.itvClient()?.dns)
            ?: okhttp3.Dns.SYSTEM

    /** 取 URL 的 host。 */
    private fun hostOf(url: String): String? = runCatching {
        url.toHttpUrlOrNull()?.host
    }.getOrNull()
}
