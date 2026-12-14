package com.github.avbox.osc.download

import java.util.concurrent.ConcurrentHashMap

/**
 * HLS 分片 CDN 慢节点熔断 + 同清单换 host（通用，零站点规则）。
 *
 * 背景：源站清单常把分片分发到同一家 CDN 的多个节点（douyinbit 家族实测
 * ft2=3.6s / ft=4.8s / ff=5.4s 握手），慢节点独占流量时吞吐被拖死。
 *
 * 机制：
 *  - 每次分片请求记录 host → 耗时样本
 *  - 某 host 样本 ≥ N 且平均耗时 ≥ 最快 host 的 SLOW_RATIO 倍 → 拉黑 COOLDOWN_MS
 *  - 拉黑期间该 host 的分片 URL 原地替换为清单内可用的最快 host（路径/参数不动，
 *    同家族 CDN 节点路径规则一致；替换后失败会走既有分片重试→跳过兜底，不会更差）
 *  - 冷却到期自动解除，重新采样
 *
 * 单 host 清单（wasu）自动无效，零开销。
 */
object HlsHostRouter {

    private const val TAG = "HlsRouter"
    /** 最少样本数：避免一次抖动就拉黑。 */
    private const val MIN_SAMPLES = 4
    /** 判慢倍率：平均耗时 ≥ 清单最快 host 的 1.8 倍。 */
    private const val SLOW_RATIO = 1.8
    /** 拉黑冷却。 */
    private const val COOLDOWN_MS = 60_000L

    private val samples = ConcurrentHashMap<String, MutableList<Long>>()
    private val bannedUntil = ConcurrentHashMap<String, Long>()

    /** 记录一次请求耗时（worker 线程调用，只保留最近 12 个样本）。 */
    fun record(host: String, elapsedMs: Long) {
        if (host.isBlank() || elapsedMs <= 0) return
        val list = samples.getOrPut(host) { MutableList(0) { 0L } }
        synchronized(list) {
            list.add(elapsedMs)
            if (list.size > 12) list.removeAt(0)
        }
        maybeBan(host)
    }

    /** 每次成功请求后评估是否该拉黑该 host。 */
    private fun maybeBan(host: String) {
        if (bannedUntil.containsKey(host)) return
        val list = samples[host] ?: return
        val avg: Long
        synchronized(list) {
            if (list.size < MIN_SAMPLES) return
            avg = list.sum() / list.size
        }
        val fastest = fastestAvg() ?: return
        // 只有存在明显更快的替代节点才拉黑（避免唯一节点被"拉黑"）
        if (avg >= fastest * SLOW_RATIO && avg >= 1500) {
            bannedUntil[host] = System.currentTimeMillis() + COOLDOWN_MS
            com.github.avbox.osc.util.DiagLog.i(
                TAG,
                "ban host=$host avg=${avg}ms fastest=${fastest}ms for ${COOLDOWN_MS / 1000}s",
            )
        }
    }

    /** 清单内最快 host 的平均耗时（排除拉黑中与自身）。 */
    private fun fastestAvg(): Long? {
        var best: Long? = null
        val now = System.currentTimeMillis()
        samples.forEach { (h, list) ->
            if (bannedUntil[h]?.let { it > now } == true) return@forEach
            val avg: Long
            synchronized(list) {
                if (list.size < MIN_SAMPLES) return@forEach
                avg = list.sum() / list.size
            }
            if (best == null || avg < best!!) best = avg
        }
        return best
    }

    /** host 是否被拉黑中。 */
    private fun isBanned(host: String): Boolean {
        val until = bannedUntil[host] ?: return false
        if (System.currentTimeMillis() > until) {
            bannedUntil.remove(host)
            com.github.avbox.osc.util.DiagLog.i(TAG, "unban host=$host (cooldown over)")
            return false
        }
        return true
    }

    /**
     * 返回替换后的分片 URL：host 拉黑中且清单内存在未拉黑的同主域 host 时，
     * 原地替换 host（路径/query/签名不动）。
     */
    fun reroute(url: String, playlistHosts: List<String>): String {
        val host = runCatching { java.net.URL(url).host }.getOrNull() ?: return url
        if (!isBanned(host)) return url
        val base = baseDomain(host) ?: return url
        val alt = playlistHosts
            .filter { it != host && !isBanned(it) && baseDomain(it) == base }
            .minByOrNull { h ->
                val list = samples[h] ?: return@minByOrNull Long.MAX_VALUE
                synchronized(list) { if (list.isEmpty()) Long.MAX_VALUE else list.sum() / list.size }
            } ?: return url
        val replaced = url.replaceFirst(host, alt)
        com.github.avbox.osc.util.DiagLog.i(TAG, "reroute $host -> $alt")
        return replaced
    }

    /** 主域：取 host 最后两段（douyinbit.top）；纯 IP 或单段域返回 null 不参与互换。 */
    private fun baseDomain(host: String): String? {
        if (host.isEmpty() || host[0].isDigit()) return null
        val parts = host.split('.')
        return if (parts.size >= 2) parts.takeLast(2).joinToString(".") else null
    }

    /** 清单 host 集合（同主域才允许互换，防跨站签名失效）。 */
    fun hostsOf(playlist: HlsPlaylist): List<String> =
        playlist.segments.mapNotNull { seg ->
            runCatching { java.net.URL(seg.url).host }.getOrNull()
        }.distinct()

    /** 任务结束清理（防跨任务样本污染）。 */
    fun reset() {
        samples.clear()
        bannedUntil.clear()
    }
}
