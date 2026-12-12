package com.github.avbox.osc.download.kernel

/**
 * Ghost-Downloader-3 内核移植：动态分片调度器。
 *
 * 移植自 Ghost features/http_pack/task.py 的 HttpSubworker 体系：
 *  - HttpSubworker：每个分片有 (index, start, position, end)，position 是已收到字节
 *  - _splitSlowest()：把最慢的分片一分为二，起新连接去抢后半段
 *  - _reassignSubworker()：剩余量够大时才拆分（避免碎片过多）
 *  - _autoSpeedUp()：速度稳定时自动加连接，并用「连接数增加比 vs 速度提升比」
 *    验证加速是否真的有效，无效则关闭加速（Ghost 的做法，避免白白压垮服务器）
 *
 * 与本项目原有 FmDownload 的区别：原实现是「固定分片数、平均分配」，
 * 遇到慢源时慢的那片拖住整体；这里改成「动态拆分最慢片」，慢源也能跑满带宽。
 */
class GhostScheduler(
    /** 最大分片数（含动态拆分出来的），与 Ghost 的 subworker 上限对应。 */
    private val maxWorkers: Int = 32,
    /** 剩余量小于该值不再拆分（字节），Ghost 对应 cfg.maxReassignSize。 */
    private val minSplitBytes: Long = 8L * 1024 * 1024,
    /** 自动加速：速度稳定所需的连续采样次数，Ghost 用 5 次 1s 采样。 */
    private val speedUpSamples: Int = 5,
    /** 自动加速：速度波动超过该比例视为不稳定，不加速。Ghost 用 0.15。 */
    private val speedUpTolerance: Double = 0.15,
) {

    /** 单个分片。 */
    data class Worker(
        val index: Int,
        val start: Long,
        /** 结束位置：动态拆分时会变短，所以是 var。 */
        var end: Long,
        /** 已收到的字节数。 */
        var received: Long = 0L,
    ) {
        val position: Long get() = start + received
        val remaining: Long get() = (end - position + 1).coerceAtLeast(0L)
    }

    /** 调度状态。 */
    class State {
        val workers = mutableListOf<Worker>()
        private var nextIndex = 0

        fun add(start: Long, end: Long): Worker {
            val w = Worker(nextIndex++, start, end)
            workers.add(w)
            return w
        }

        /** 找到最慢（剩余最多）的分片。 */
        fun slowest(): Worker? = workers.maxByOrNull { it.remaining }

        /** 找到最慢分片右侧那个「还没收到数据」的分片（Ghost 的 _emptyRightOf）。 */
        fun emptyRightOf(w: Worker): Worker? {
            val i = workers.indexOf(w)
            if (i < 0 || i + 1 >= workers.size) return null
            val right = workers[i + 1]
            return if (right.received == 0L) right else null
        }
    }

    /** 把最慢分片一分为二：原片保留前半，新片拿后半。返回新片或 null。 */
    fun splitSlowest(state: State, count: Int = 2): Worker? {
        if (state.workers.size >= maxWorkers) return null
        val slowest = state.slowest() ?: return null
        val remaining = slowest.remaining
        if (remaining < minSplitBytes) return null
        val actual = minOf(count.toLong(), remaining / minSplitBytes).toInt()
        if (actual < 2) return null

        val base = remaining / actual
        val remainder = remaining % actual
        val oldEnd = slowest.end
        // 原片缩短到前 1/actual
        slowest.end = slowest.position + base + remainder - 1

        var newWorker: Worker? = null
        var start = slowest.end + 1
        for (i in 0 until actual - 1) {
            val w = state.add(start, start + base - 1)
            start += base
            newWorker = w
        }
        // 最后一片吃掉原来的尾巴
        newWorker?.end = oldEnd
        return newWorker
    }

    /**
     * 重新分配：只有当最慢分片剩余量足够大时才拆分。
     * 返回是否发生了拆分。
     */
    fun reassign(state: State): Boolean {
        val slowest = state.slowest() ?: return false
        if (slowest.remaining < minSplitBytes) return false
        return splitSlowest(state) != null
    }

    /** 自动加速的判定结果。 */
    class SpeedUpState {
        val speedHistory = ArrayDeque<Long>()
        var accelerated = false
        var initialWorkers = 0
        var initialSpeed = 0L
        var checkStartMs = 0L
    }

    /**
     * 自动加速：连续采样速度，若稳定（波动 < tolerance）则尝试加连接。
     *
     * @param state 当前分片状态
     * @param speedUp 自动加速状态
     * @param currentSpeed 本次采样的速度（字节/秒）
     * @param nowMs 当前时间戳
     * @param onSplit 拆分回调：真正起新连接时调用
     * @return 是否触发了拆分
     */
    fun autoSpeedUp(
        state: State,
        speedUp: SpeedUpState,
        currentSpeed: Long,
        nowMs: Long,
        onSplit: (Worker) -> Unit,
    ): Boolean {
        if (speedUp.accelerated) return false
        speedUp.speedHistory.addLast(currentSpeed)
        while (speedUp.speedHistory.size > speedUpSamples) speedUp.speedHistory.removeFirst()
        if (speedUp.speedHistory.size < speedUpSamples) return false

        val avg = speedUp.speedHistory.average()
        if (avg == 0.0) return false
        val maxDeviation = speedUp.speedHistory.maxOf { kotlin.math.abs(it.toDouble() - avg) / avg }
        if (maxDeviation > speedUpTolerance) return false

        if (speedUp.checkStartMs == 0L) {
            speedUp.initialWorkers = state.workers.size
            speedUp.initialSpeed = avg.toLong()
            speedUp.checkStartMs = nowMs
            // 第一次：加 4 个连接（Ghost 的 for _ in range(4)）
            var added = 0
            while (added < 4) {
                val w = splitSlowest(state) ?: break
                onSplit(w)
                added++
            }
            return added > 0
        }

        val elapsed = nowMs - speedUp.checkStartMs
        if (elapsed <= 5_000L) return false

        val workerRatio =
            (state.workers.size - speedUp.initialWorkers).toDouble() / speedUp.initialWorkers.coerceAtLeast(1).toDouble()
        val speedRatio = (avg - speedUp.initialSpeed) / speedUp.initialSpeed.coerceAtLeast(1).toDouble()
        if (workerRatio <= 0 || speedRatio < 0.8 * workerRatio) {
            // 加了连接但没提速 → 判定加速无效，关闭（Ghost 的 isAccelerated）
            speedUp.accelerated = true
            return false
        }
        speedUp.checkStartMs = nowMs
        speedUp.initialWorkers = state.workers.size
        speedUp.initialSpeed = avg.toLong()
        var added = 0
        while (added < 4) {
            val w = splitSlowest(state) ?: break
            onSplit(w)
            added++
        }
        return added > 0
    }
}
