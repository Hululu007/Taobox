package com.github.avbox.osc.net

import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * DNS 结果缓存：视频源常按域名拉分片，系统解析每次都有几十毫秒开销。
 * 命中缓存的解析结果直接返回，显著缩短首帧前的连接建立时间。
 */
class CachingDns(private val upstream: okhttp3.Dns) : okhttp3.Dns {

    override fun lookup(hostname: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        val hit = cache[hostname]
        if (hit != null && now - hit.at < TTL_MS && hit.addrs.isNotEmpty()) {
            return hit.addrs
        }
        // 上游（DoH）慢或失败时，直接走系统 DNS，不让整条链路等 DoH 超时。
        // 上游失败也不再阻塞：超时返回空列表让调用方按 UnknownHost 处理。
        val resolved = try {
            upstream.lookup(hostname)
        } catch (e: Throwable) {
            try {
                okhttp3.Dns.SYSTEM.lookup(hostname)
            } catch (t: Throwable) {
                emptyList()
            }
        }
        if (resolved.isNotEmpty()) {
            if (cache.size > MAX_ENTRIES) cache.clear()
            cache[hostname] = Entry(resolved, now)
        }
        return resolved
    }

    /**
     * IPv4 优先的 DNS（保留上游解析链）。
     *
     * 有些设备只有 IPv6 出口（移动网络常见），而 CDN 解析出的 IPv6（如 Cloudflare 的
     * 2606:4700:3032::ac43:8136）走 IPv6 连不通 → 每分片 connect 要几秒甚至超时，
     * 表现为"下载很慢 + 频繁失败"。
     *
     * 这里**不丢弃 IPv6**：只把 IPv4 排到前面、IPv6 留在后面，
     * OkHttp 会按顺序逐个尝试连接 —— 纯 IPv4 源走 IPv4，纯 IPv6 源仍能用 IPv6。
     * 上游保持不变（项目的 hosts 映射 + DoH 链路完整保留）。
     */
    class Ipv4First(private val upstream: okhttp3.Dns) : okhttp3.Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val all = upstream.lookup(hostname)
            if (all.size <= 1) return all
            val v4 = all.filterIsInstance<Inet4Address>()
            if (v4.isEmpty()) return all          // 只有 IPv6 → 保持原样
            val v6 = all.filter { it !is Inet4Address }
            return v4 + v6
        }
    }

    private class Entry(val addrs: List<InetAddress>, val at: Long)

    companion object {
        private const val TTL_MS = 10L * 60L * 1000L
        private const val MAX_ENTRIES = 256
        private val cache = ConcurrentHashMap<String, Entry>()

        fun clear() = cache.clear()
    }
}
