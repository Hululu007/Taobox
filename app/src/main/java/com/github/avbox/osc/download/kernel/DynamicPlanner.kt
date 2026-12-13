package com.github.avbox.osc.download.kernel

/**
 * 动态分段调度器 —— 移植自 misterdownloadmanager（crates/engine/src/planner.rs）。
 *
 * 版权：misterdownloadmanager GPL-3.0；本项目 AGPL-3.0，兼容。
 *
 * 与 Ghost 的简化版 splitSlowest 相比，这个调度器多解决了几个实际问题：
 *  1. **拆分点 4096 对齐**：拆分点向下取整到 4096 边界。分片跨块时部分服务端/CDN 会拒绝
 *     或返回异常范围，对齐后不会。
 *  2. **空闲连接先接管"还没开始收数据"的段**：比"只拆最慢的"更激进，连接一空闲就有活干。
 *  3. **慢但稳定 ≠ 卡死**：静默次数要超过它自己历史最长停顿的 STALL_GAPS 倍才判定卡死，
 *     否则慢速但持续有数据的连接会被误杀（这正是"下载过程中频繁停顿/反复重连"的来源）。
 *  4. **从已声明位置拆分**：拆分点永远落在还没被任何人写的位置，绝不切进正在写的字节。
 *  5. **抢占未开始的段**：一个连接长时间没开始收数据（请求还在路上），它的段可以被别人接手。
 *
 * 设计原则（照抄原注释）：
 *   连接空闲时依次：
 *     a) 接手一个未分配且未完成的段（续传后/失败后）
 *     b) 接手刚完成那段的后继段——如果后继段的连接还没开始收数据且已等够 preempt_after
 *     c) 否则把最大的剩余段对半拆，自己拿上半（每半小于 min_split 就不拆）
 */
class DynamicPlanner(
    /** 总大小（字节）。 */
    private val size: Long,
    /** 小于这个值的段不再拆分。 */
    private val minSplit: Long = 8L * 1024 * 1024,
) {

    companion object {
        /** 拆分点对齐边界。 */
        const val ALIGN: Long = 4096L

        /** 静默多少次历史最长停顿才判定卡死。 */
        const val STALL_GAPS: Int = 4
    }

    /** 一个段（半开区间 [start, end)）。 */
    class Segment(
        val start: Long,
        var end: Long,
        /** 负责这个段的连接 id，null=未分配。 */
        var worker: Int? = null,
        /** 已经被声明（正在写）的位置。 */
        var reserved: Long = 0L,
        /** 是否已经开始收数据。 */
        var receiving: Boolean = false,
        /** 历史最长停顿（毫秒）。 */
        var longestGap: Long = 0L,
        /** 最近一次收到数据的时间。 */
        var heardAt: Long = 0L,
        /** 开始收数据的时间。 */
        var listeningSince: Long = 0L,
    ) {
        /** 未声明的部分长度。 */
        val unclaimed: Long get() = (end - reserved).coerceAtLeast(0L)

        /** 该段被切掉的起点（拆分时用）。 */
        var cutAt: Long = 0L
    }

    private val segments = ArrayList<Segment>()

    /** 连接 id → 该连接当前负责的段索引。 */
    private val assignments = HashMap<Int, Int>()

    /** 分配给新连接的段。 */
    data class Assignment(
        val worker: Int,
        val from: Long,
        val to: Long,
        /** 已声明（已写入）的字节数。 */
        val written: Long,
    )

    init {
        if (size > 0) segments.add(Segment(0, size))
    }

    /** 当前段列表。 */
    fun segments(): List<Segment> = segments

    /** 已分配完成的字节数。 */
    fun downloaded(): Long = segments.sumOf { it.reserved }

    /** 是否全部完成。 */
    fun isComplete(): Boolean = segments.all { it.unclaimed <= 0 }

    /** 活跃连接数。 */
    fun activeWorkers(): Int = assignments.size

    /** 把最初的连接平铺到若干个等大的段（misterdownloadmanager 的 spread）。 */
    fun spread(n: Int) {
        if (segments.count { it.worker != null } > 1) return
        if (segments.isEmpty()) return
        // 按未声明长度从大到小，每次给当前最小的段多分一段
        val target = n.coerceAtLeast(1)
        val counts = IntArray(segments.size) { 1 }
        var given = segments.size
        while (given < target) {
            // 找"分到的份数 / 未声明长度"最小的段，再给它一份
            var bestIdx = -1
            var bestRatio = Double.MAX_VALUE
            segments.forEachIndexed { i, s ->
                if (s.unclaimed <= 0) return@forEachIndexed
                val ratio = s.unclaimed.toDouble() / (counts[i] + 1)
                if (ratio < bestRatio) {
                    bestRatio = ratio
                    bestIdx = i
                }
            }
            if (bestIdx < 0) break
            val seg = segments[bestIdx]
            if (seg.unclaimed / (counts[bestIdx] + 1) < minSplit) break
            // 在段的中部切开
            val cut = alignDown(seg.start + seg.unclaimed / 2)
            if (cut <= seg.start || cut >= seg.end) break
            val right = Segment(cut, seg.end)
            seg.end = cut
            seg.reserved = seg.reserved.coerceAtMost(cut)
            segments.add(bestIdx + 1, right)
            counts[bestIdx] += 1
            given++
        }
    }

    /**
     * 连接空闲时领活。按优先级：
     *  1. 未分配且未完成的段
     *  2. 抢占"还没开始收数据"的段（对方连接没开始收且已等够 preemptAfter）
     *  3. 拆分最大的剩余段，自己拿上半
     */
    fun assign(
        worker: Int,
        preemptAfterMs: Long = 3_000L,
        nowMs: Long = System.currentTimeMillis(),
    ): Assignment? {
        // 1) 未分配的段
        val unassigned = segments.indexOfFirst { it.worker == null && it.unclaimed > 0 }
        if (unassigned >= 0) {
            return give(unassigned, worker)
        }
        // 2) 抢占还没开始收数据的段（对方的请求还在路上）
        val preemptable = segments.indexOfFirst {
            it.worker != null && it.worker != worker && !it.receiving &&
                (nowMs - it.heardAt) >= preemptAfterMs
        }
        if (preemptable >= 0) {
            return give(preemptable, worker)
        }
        // 3) 拆分最大的剩余段，自己拿上半
        val biggest = segments.withIndex()
            .filter { it.value.unclaimed > minSplit }
            .maxByOrNull { it.value.unclaimed } ?: return null
        val cut = alignDown(biggest.value.start + biggest.value.unclaimed / 2)
        if (cut <= biggest.value.start || cut >= biggest.value.end) return null
        // 右侧新段给自己，左侧留给原连接
        val right = Segment(cut, biggest.value.end)
        right.worker = worker
        right.reserved = cut
        right.receiving = false
        segments.add(biggest.index + 1, right)
        assignments[worker] = biggest.index + 1
        return Assignment(worker, cut, right.end, 0)
    }

    /** 把第 idx 段整体交给 worker。 */
    private fun give(idx: Int, worker: Int): Assignment {
        val s = segments[idx]
        val old = s.worker
        if (old != null) assignments.remove(old)
        s.worker = worker
        s.reserved = s.start
        s.receiving = false
        assignments[worker] = idx
        return Assignment(worker, s.start, s.end, 0)
    }

    /**
     * 连接声明要写 [pos, pos+len) 这段字节。
     * 必须在真正写之前调用——保证拆分永远不会切进正在写的字节。
     *
     * @return 实际授予的字节数（0 表示拒绝）
     */
    fun claim(worker: Int, pos: Long, len: Long, nowMs: Long = System.currentTimeMillis()): Long {
        val idx = assignments[worker] ?: return 0
        val s = segments.getOrNull(idx) ?: return 0
        if (pos != s.reserved) return 0
        val n = minOf(len, s.unclaimed)
        if (n <= 0) return 0
        s.reserved += n
        // 记录停顿：只在"已经开始收数据"之后才算，首包等待不算停顿
        if (s.receiving && s.listeningSince > 0) {
            val gap = nowMs - s.listeningSince
            if (gap > s.longestGap) s.longestGap = gap
        }
        s.heardAt = nowMs
        s.listeningSince = nowMs
        s.receiving = true
        return n
    }

    /** 连接写完一段后提交。 */
    fun commit(worker: Int, pos: Long, len: Long) {
        val idx = assignments[worker] ?: return
        val s = segments.getOrNull(idx) ?: return
        if (pos + len <= s.reserved) {
            s.reserved = maxOf(s.reserved, pos + len)
        }
    }

    /** 释放连接（失败/取消）。 */
    fun release(worker: Int) {
        val idx = assignments.remove(worker) ?: return
        segments.getOrNull(idx)?.worker = null
    }

    /**
     * 取走一个卡死的段（静默太久）。
     * 判定：静默时间超过该连接自己历史最长停顿的 STALL_GAPS 倍——慢但稳定的不会被误杀。
     */
    fun takeStalled(worker: Int, nowMs: Long = System.currentTimeMillis()): Assignment? {
        release(worker)
        var target = -1
        var targetRemaining = 0L
        segments.forEachIndexed { i, s ->
            if (s.unclaimed <= 0) return@forEachIndexed
            if (!isQuiet(s, nowMs)) return@forEachIndexed
            if (s.unclaimed > targetRemaining) {
                targetRemaining = s.unclaimed
                target = i
            }
        }
        if (target < 0) return null
        val s = segments[target]
        if (!s.receiving) {
            // 还没开始收数据 → 整段交给新连接
            return give(target, worker)
        }
        // 已经开始收数据 → 切掉卡住的部分，剩下的给别人
        val cut = alignDown(s.reserved)
        if (cut <= s.start) return give(target, worker)
        val right = Segment(cut, s.end)
        s.end = cut
        s.reserved = cut
        segments.add(target + 1, right)
        right.worker = worker
        assignments[worker] = target + 1
        return Assignment(worker, cut, right.end, 0)
    }

    /** 该段是否静默太久（超过自己历史最长停顿的 STALL_GAPS 倍）。 */
    private fun isQuiet(s: Segment, nowMs: Long): Boolean {
        if (s.longestGap <= 0) return false
        val quietFor = nowMs - s.heardAt
        return quietFor > s.longestGap * STALL_GAPS
    }

    /** 向下对齐到 4096 边界。 */
    private fun alignDown(v: Long): Long = (v / ALIGN) * ALIGN
}
