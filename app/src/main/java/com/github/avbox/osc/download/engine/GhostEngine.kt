package com.github.avbox.osc.download.engine

import com.github.avbox.osc.download.HttpFetch
import com.github.avbox.osc.util.DiagLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Ghost-Downloader-3 式直链内核（纯 Kotlin/OkHttp，无 NDK/Python 依赖）。
 *
 * 移植的核心机制（对齐 Ghost features/http_pack/task.py 与 misterdownloadmanager planner.rs）：
 *  1. 显式分片边界 (start, end)，运行中拆分剩余量最大的分片（Ghost _splitSlowest），
 *     拆分点向下对齐 4096（misterdownloadmanager ALIGN）。
 *  2. 抢占 3s 未开始收数据的连接（preempt）：该连接的请求还在路上，段留着白等。
 *  3. 自动加速：速度平稳窗口时拆分加连接，5s 后验证速度提升，无效则关闭加速（_autoSpeedUp）。
 *  4. 严格 Range 校验（RFC 9110）：响应必须 206 且 Content-Range 与请求一致，
 *     服务器无视 Range 直接给 200 全文 → 判定 REJECT 回退 FmEngine。
 *  5. 永久状态码（400/401/403/404/405/410/451）不重试（Ghost PERMANENT_STATUS）。
 *  6. .ghd 断点文件，与 Ghost-Downloader-3 兼容：每分片 24 字节 start/pos/end 三元组 LE。
 *  7. 分片写独立临时文件、完成后按序合并（不并发 seek 写同一目标文件——
 *     并发 seek 抢锁实测会塌速度，对齐 N_m3u8DL-RE 分片模型）。
 *
 * 适用性自查（REJECT_* → 门面自动回退 FmEngine）：探测失败 / 大小未知 / 不支持 Range /
 * 小文件（< 4MB，Fm 单请求探测更省）/ 永久状态码。
 */
class GhostEngine : DirectEngine {

    override val id = "ghost"

    // ---------- 分片模型 ----------

    private class Piece(
        val id: Int,
        val start: Long,
        var end: Long,
        val partFile: File,
    ) {
        @Volatile var position: Long = start
        @Volatile var done = false
        @Volatile var failed = false
        @Volatile var retries = 0
        @Volatile var started = false
        @Volatile var preempted = false
        @Volatile var lastActivity = System.currentTimeMillis()
        val remaining: Long get() = (end - position + 1).coerceAtLeast(0)
    }

    companion object {
        private const val TAG = "GhostEngine"
        private const val BUFFER = 64 * 1024
        private const val GHD_SUFFIX = ".ghd"
        private const val PART_PREFIX = ".ghostpart"
        /** 拆分点对齐边界（misterdownloadmanager ALIGN）：跨块边界部分 CDN 拒绝。 */
        private const val ALIGN = 4096L
        /** 剩余小于此值的分片不再拆分。 */
        private const val MIN_SPLIT = 8L * 1024 * 1024
        /** 总大小小于此值不启用 ghost（Fm 单请求探测更省）。 */
        private const val REJECT_SIZE = 4L * 1024 * 1024
        /** 连接 3s 没开始收数据就可被抢占。 */
        private const val PREEMPT_MS = 3_000L
        /** 自动加速的验证窗口。 */
        private const val SPEEDUP_WINDOW_MS = 5_000L
        /** 单分片最大重试次数。 */
        private const val MAX_RETRIES = 3
        /** 永久状态码：不重试（Ghost PERMANENT_STATUS）。 */
        private val PERMANENT = setOf(400, 401, 403, 404, 405, 410, 451)

        /** 清理 ghost 分片半成品（门面回退 fm 前调用；.ghd 保留给暂停续传）。 */
        fun cleanup(target: File) {
            val dir = target.parentFile ?: return
            val prefix = target.name + PART_PREFIX
            dir.listFiles { f -> f.name.startsWith(prefix) }?.forEach { runCatching { it.delete() } }
            // ghost 不写 target 本体；若它是本引擎建的空壳则删掉，别让 FmDownload 续传误判
            runCatching { if (target.exists() && target.length() == 0L) target.delete() }
        }
    }

    private val pieces = CopyOnWriteArrayList<Piece>()
    private val pieceIds = AtomicInteger(0)
    private val received = AtomicLong(0)
    private val speedUpDisabled = AtomicBoolean(false)
    /** 致命错误（永久状态码 / Range 违约）：整单立即失败，不做无谓重试。 */
    @Volatile private var fatalMessage: String? = null

    // ---------- 探测 ----------

    /**
     * GET bytes=0-0 探测：206 → 支持 Range，总量在 Content-Range；
     * 200 → 服务器无视 Range；永久状态码原样返回 code。
     * 返回 (total, supportsRange, code)；网络异常返回 null。
     */
    private fun probe(url: String, headers: Map<String, String>): Triple<Long, Boolean, Int>? = runCatching {
        HttpFetch.range(url, 0L, 0L, headers).use { resp ->
            val code = resp.code
            if (code == 206) {
                Triple(resp.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1L, true, code)
            } else if (code == 200) {
                Triple(resp.header("Content-Length")?.toLongOrNull() ?: -1L, false, code)
            } else {
                Triple(-1L, false, code)
            }
        }
    }.getOrElse { null }

    // ---------- 断点（.ghd，与 Ghost-Downloader-3 兼容：24B/分片 start/pos/end LE） ----------

    private fun saveRecord(ghd: File) {
        runCatching {
            val tmp = File(ghd.parentFile, ghd.name + ".tmp")
            RandomAccessFile(tmp, "rw").use { raf ->
                raf.setLength(0L)
                pieces.sortedBy { it.start }.forEach { p ->
                    raf.writeLong(p.start)
                    raf.writeLong(p.position)
                    raf.writeLong(p.end)
                }
            }
            if (ghd.exists()) ghd.delete()
            tmp.renameTo(ghd)
        }
    }

    private fun loadRecord(ghd: File): List<Triple<Long, Long, Long>> = runCatching {
        if (!ghd.exists() || ghd.length() == 0L || ghd.length() % 24L != 0L) return@runCatching emptyList()
        val out = ArrayList<Triple<Long, Long, Long>>()
        RandomAccessFile(ghd, "r").use { raf ->
            while (raf.filePointer < raf.length()) {
                val s = raf.readLong()
                val pos = raf.readLong()
                val e = raf.readLong()
                out.add(Triple(s, pos, e))
            }
        }
        out
    }.getOrElse { emptyList() }

    private fun partFileOf(target: File, id: Int): File =
        File(target.parentFile, target.name + PART_PREFIX + id)

    // ---------- 主流程 ----------

    override suspend fun download(
        url: String,
        target: File,
        headers: Map<String, String>,
        threads: Int,
        onProgress: (done: Long, total: Long, speed: Long) -> Unit,
        stopped: () -> Boolean,
        canceled: () -> Boolean,
    ): EngineResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        target.parentFile?.mkdirs()

        // 1) 探测
        val p = probe(url, headers)
        when {
            p == null -> return@withContext EngineResult(false, null, -1L, "REJECT_PROBE_FAILED")
            p.third in PERMANENT -> throw IOException("http ${p.third} for $url")
            !p.second -> return@withContext EngineResult(false, null, p.first, "REJECT_NO_RANGE")
            p.first <= 0 -> return@withContext EngineResult(false, null, -1L, "REJECT_SIZE_UNKNOWN")
            p.first < REJECT_SIZE -> return@withContext EngineResult(false, null, p.first, "REJECT_SMALL_FILE")
        }
        val total = p.first
        val ghd = File(target.parentFile, target.name + GHD_SUFFIX)

        // 2) 恢复断点（position 与 part 实际落盘量对齐：ghd 每秒一存，可能落后）
        pieces.clear()
        received.set(0)
        pieceIds.set(0)
        val resumed = loadRecord(ghd)
        if (resumed.isNotEmpty()) {
            resumed.forEach { (s, pos, e) ->
                if (e < s) return@forEach
                val id = pieceIds.getAndIncrement()
                val pf = partFileOf(target, id)
                val onDisk = if (pf.exists()) pf.length() else 0L
                val realPos = minOf(pos, s + onDisk).coerceIn(s, e + 1)
                runCatching { RandomAccessFile(pf, "rw").use { it.setLength(realPos - s) } }
                val piece = Piece(id, s, e, pf)
                piece.position = realPos
                if (realPos > e) piece.done = true
                pieces.add(piece)
                received.addAndGet(realPos - s)
            }
            DiagLog.i(TAG, "resume pieces=${pieces.size} received=${received.get()}/${total}")
        }

        // 3) 无断点：均分初始分片
        if (pieces.isEmpty()) {
            ghd.delete()
            val n = threads.coerceIn(1, 32)
                .coerceAtMost((total / MIN_SPLIT).toInt().coerceAtLeast(1))
            val base = total / n
            val rem = total % n
            var start = 0L
            for (i in 0 until n) {
                val len = base + if (i < rem) 1 else 0
                if (len <= 0) continue
                val id = pieceIds.getAndIncrement()
                pieces.add(Piece(id, start, start + len - 1, partFileOf(target, id)))
                start += len
            }
        }
        if (pieces.isEmpty()) return@withContext EngineResult(false, null, total, "no pieces")

        val maxWorkers = (threads * 2).coerceIn(2, 32)
        val pool = Executors.newFixedThreadPool(maxWorkers)
        val futures = ConcurrentHashMap<Int, Future<*>>()
        try {
            // 4) 启动初始分片
            pieces.forEach { submitPiece(pool, futures, url, headers, it) }

            // 5) 监控循环：进度 / 断点 / 拆分 / 抢占 / 加速
            var lastBytes = 0L
            var lastTs = System.currentTimeMillis()
            var speedUpTs = 0L
            var speedAtSpeedUp = 0L
            while (true) {
                Thread.sleep(1000)
                if (canceled() || stopped() || fatalMessage != null) break
                val now = System.currentTimeMillis()
                val dt = now - lastTs
                val speed = if (dt > 0) (received.get() - lastBytes) * 1000 / dt else 0L
                lastBytes = received.get()
                lastTs = now
                onProgress(received.get(), total, speed)
                saveRecord(ghd)
                DiagLog.d(
                    TAG,
                    "speed=${speed / 1e6}MB/s pieces=${pieces.size}/${maxWorkers} " +
                        "done=${pieces.count { it.done }} received=${received.get() / 1e6}MB",
                )
                if (futures.values.all { it.isDone }) break

                retryFailed(pool, futures, url, headers)
                splitOrPreempt(pool, futures, url, headers, maxWorkers)

                // 自动加速：窗口到期 → 拆最大分片加连接；下窗口验证无效 → 关加速
                if (!speedUpDisabled.get() && pieces.size < maxWorkers &&
                    now - speedUpTs >= SPEEDUP_WINDOW_MS
                ) {
                    if (speedUpTs > 0L && speedAtSpeedUp > 0L && speed < speedAtSpeedUp * 11 / 10) {
                        speedUpDisabled.set(true)
                        DiagLog.i(TAG, "speedup ineffective (${speed / 1e6}MB/s vs ${speedAtSpeedUp / 1e6}MB/s), disabled")
                    } else {
                        speedUpTs = now
                        speedAtSpeedUp = speed
                        splitLargest(pool, futures, url, headers, maxWorkers)
                    }
                }
            }

            // 6) 收尾：等所有分片任务退出
            futures.values.forEach { f ->
                try {
                    f.get()
                } catch (e: Exception) {
                    if (fatalMessage == null && e.message != null) fatalMessage = e.message
                }
            }
        } finally {
            try {
                pool.shutdownNow()
            } catch (_: Throwable) {
            }
        }

        // 7) 结果判定
        if (fatalMessage != null) {
            GhostEngine.cleanup(target)
            val msg = fatalMessage ?: "ghost fatal"
            if (msg.startsWith("REJECT")) return@withContext EngineResult(false, null, total, msg)
            throw IOException(msg)
        }
        if (canceled()) {
            cleanup(target)
            ghd.delete()
            return@withContext EngineResult(false, null, total, "CANCELED")
        }
        if (stopped()) {
            // 暂停：保留 .ghd 与分片文件，下次续传
            saveRecord(ghd)
            return@withContext EngineResult(false, null, total, "STOPPED")
        }
        val failedPiece = pieces.firstOrNull { it.failed && !it.done }
        if (failedPiece != null) {
            DiagLog.i(TAG, "piece ${failedPiece.id} exhausted retries")
            GhostEngine.cleanup(target)
            return@withContext EngineResult(false, null, total, "piece ${failedPiece.id} failed")
        }
        if (!merge(target)) {
            GhostEngine.cleanup(target)
            return@withContext EngineResult(false, null, total, "ghost merge failed")
        }
        if (target.length() != total) {
            val err = "ghost size mismatch ${target.length()}/$total"
            DiagLog.i(TAG, err)
            GhostEngine.cleanup(target)
            return@withContext EngineResult(false, null, total, err)
        }
        ghd.delete()
        DiagLog.i(TAG, "done received=${received.get()} cost=${System.currentTimeMillis() - t0}ms")
        EngineResult(true, target, total)
    }

    // ---------- 分片执行 ----------

    private fun submitPiece(
        pool: ExecutorService,
        futures: ConcurrentHashMap<Int, Future<*>>,
        url: String,
        headers: Map<String, String>,
        piece: Piece,
    ) {
        futures[piece.id] = pool.submit { runPiece(url, headers, piece) }
    }

    /** 重试前把 part 文件截断到 position，保证 append 无脏数据错位。 */
    private fun truncateTo(piece: Piece) {
        runCatching {
            RandomAccessFile(piece.partFile, "rw").use { raf ->
                raf.setLength((piece.position - piece.start).coerceAtLeast(0L))
            }
        }
    }

    private fun runPiece(url: String, headers: Map<String, String>, piece: Piece) {
        try {
            // 恢复/重试：按 part 落盘量对齐 position（write 循环中途异常时 flush 不完整）
            val onDisk = if (piece.partFile.exists()) piece.partFile.length() else 0L
            piece.position = piece.start + onDisk
            if (piece.position > piece.end + 1) piece.position = piece.end + 1
            if (piece.position > piece.end) {
                piece.done = true
                return
            }
            piece.lastActivity = System.currentTimeMillis()
            piece.started = false
            HttpFetch.range(url, piece.position, piece.end, headers).use { resp ->
                // 严格 Range 校验（RFC 9110）
                if (resp.code in PERMANENT) {
                    fatalMessage = "http ${resp.code} for $url"
                    piece.failed = true
                    return
                }
                if (resp.code == 200) {
                    // probe 时 206、分片请求回 200：该分片被 CDN 无视 Range。
                    // 先按失败重投（部分 CDN 偶发），重投耗尽仍 200 才整单 REJECT
                    piece.failed = true
                    piece.retries = MAX_RETRIES
                    return
                }
                if (resp.code != 206) {
                    piece.failed = true
                    return
                }
                val cr = resp.header("Content-Range") ?: ""
                val crStart = cr.substringAfter("bytes ").substringBefore('-').toLongOrNull()
                val crEnd = cr.substringBefore('/').substringAfter('-').toLongOrNull()
                if (crStart != piece.position || (crEnd != null && crEnd > piece.end)) {
                    // 部分分片被 CDN 回错范围（无视 Range 回全文/错起点）：
                    // 该分片按失败重投（同 host 其他分片可能正常），不整单 fatal
                    DiagLog.i(TAG, "range mismatch piece=${piece.id}: asked ${piece.position}-${piece.end}, got $cr")
                    piece.failed = true
                    return
                }
                piece.started = true
                piece.lastActivity = System.currentTimeMillis()
                truncateTo(piece)
                val body = resp.body ?: run {
                    piece.failed = true
                    return
                }
                body.byteStream().use { input ->
                    BufferedOutputStream(FileOutputStream(piece.partFile, true), BUFFER).use { out ->
                        val buf = ByteArray(BUFFER)
                        while (piece.position <= piece.end) {
                            if (piece.preempted) return
                            val want = minOf(buf.size.toLong(), piece.end - piece.position + 1).toInt()
                            val n = input.read(buf, 0, want)
                            if (n < 0) {
                                if (piece.position <= piece.end) {
                                    piece.failed = true
                                    return
                                }
                                break
                            }
                            out.write(buf, 0, n)
                            out.flush()
                            piece.position += n
                            received.addAndGet(n.toLong())
                            piece.lastActivity = System.currentTimeMillis()
                        }
                    }
                }
                piece.done = piece.position > piece.end
            }
        } catch (e: Exception) {
            if (!piece.preempted) piece.failed = true
        } finally {
            piece.lastActivity = System.currentTimeMillis()
        }
    }

    // ---------- 调度：失败重投 / 抢占 / 拆分 / 加速 ----------

    private fun retryFailed(
        pool: ExecutorService,
        futures: ConcurrentHashMap<Int, Future<*>>,
        url: String,
        headers: Map<String, String>,
    ) {
        if (fatalMessage != null) return
        val bad = pieces.firstOrNull { it.failed && !it.done } ?: return
        if (bad.retries >= MAX_RETRIES) return // 留给整单失败判定
        bad.retries++
        bad.failed = false
        DiagLog.i(TAG, "retry piece ${bad.id} attempt=${bad.retries} pos=${bad.position}")
        truncateTo(bad)
        submitPiece(pool, futures, url, headers, bad)
    }

    private fun splitOrPreempt(
        pool: ExecutorService,
        futures: ConcurrentHashMap<Int, Future<*>>,
        url: String,
        headers: Map<String, String>,
        maxWorkers: Int,
    ) {
        if (pieces.size >= maxWorkers || fatalMessage != null) return
        // 1) 抢占：3s 没开始收数据的分片（请求还在路上）→ 换新连接重下整段
        val now = System.currentTimeMillis()
        val stuck = pieces.firstOrNull {
            !it.done && !it.failed && !it.started && (now - it.lastActivity) >= PREEMPT_MS
        }
        if (stuck != null) {
            val id = pieceIds.getAndIncrement()
            val dir = stuck.partFile.parentFile ?: File(".")
            val fresh = Piece(id, stuck.start, stuck.end, File(dir, targetName(stuck.partFile) + PART_PREFIX + id))
            // 旧分片从列表除名：partFile 已删，留着会让 merge 撞 incomplete
            pieces.remove(stuck)
            stuck.preempted = true
            stuck.done = true
            received.addAndGet(-(stuck.position - stuck.start))
            runCatching { stuck.partFile.delete() }
            submitPiece(pool, futures, url, headers, fresh)
            DiagLog.i(TAG, "preempt piece ${stuck.id} (no data ${PREEMPT_MS}ms) -> fresh $id ${fresh.start}-${fresh.end}")
            return
        }
        // 2) 拆分剩余量最大的分片
        splitLargest(pool, futures, url, headers, maxWorkers)
    }

    private fun targetName(partFile: File): String =
        partFile.name.substringBefore(PART_PREFIX)

    private fun splitLargest(
        pool: ExecutorService,
        futures: ConcurrentHashMap<Int, Future<*>>,
        url: String,
        headers: Map<String, String>,
        maxWorkers: Int,
    ) {
        if (pieces.size >= maxWorkers) return
        val victim = pieces.filter { !it.done && !it.failed && !it.preempted }.maxByOrNull { it.remaining }
            ?: return
        if (victim.remaining < MIN_SPLIT) return
        var mid = victim.position + victim.remaining / 2
        mid = mid / ALIGN * ALIGN
        if (mid <= victim.position || mid > victim.end) return
        val id = pieceIds.getAndIncrement()
        val dir = victim.partFile.parentFile ?: return
        val fresh = Piece(id, mid, victim.end, File(dir, targetName(victim.partFile) + PART_PREFIX + id))
        // 关键：同步缩短原分片边界，否则两片重叠写同一段数据
        victim.end = mid - 1
        pieces.add(fresh)
        if (victim.position > victim.end) victim.done = true
        submitPiece(pool, futures, url, headers, fresh)
        DiagLog.i(TAG, "split piece ${victim.id} -> ${victim.start}-${victim.end} + fresh $id ${fresh.start}-${fresh.end}")
    }

    // ---------- 合并 ----------

    private fun merge(target: File): Boolean = runCatching {
        val ordered = pieces.sortedBy { it.start }
        target.outputStream().use { out ->
            val buf = ByteArray(BUFFER)
            ordered.forEach { p ->
                if (!p.done || !p.partFile.exists()) error("piece ${p.id} incomplete")
                if (p.partFile.length() != p.end - p.start + 1) {
                    error("piece ${p.id} size ${p.partFile.length()} != ${p.end - p.start + 1}")
                }
                p.partFile.inputStream().use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            out.flush()
        }
        pieces.forEach { runCatching { it.partFile.delete() } }
        true
    }.getOrElse {
        DiagLog.i(TAG, "merge failed: ${it.message}")
        false
    }
}
