package com.github.avbox.osc.sourcedata

import java.util.LinkedHashMap

/**
 * 详情内存缓存（上游 DetailMemoryCache 移植）：同一源+同一影片短时间内重复进详情
 * 直接命中缓存的原始响应体，省去重新请求源站。TTL 过期自动失效，LRU 容量上限。
 * 缓存键 = sourceKey|vodId（与请求一一对应，切源/切剧自然不同键）。
 */
class DetailMemoryCache(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val capacity: Int = DEFAULT_CAPACITY,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    private class Entry(val body: String, val at: Long)

    private val entries = object : LinkedHashMap<String, Entry>(capacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>): Boolean =
            size > capacity
    }

    @Synchronized
    fun get(key: String): String? {
        val entry = entries[key] ?: return null
        if (clock() - entry.at > ttlMs) {
            entries.remove(key)
            return null
        }
        return entry.body
    }

    @Synchronized
    fun put(key: String, body: String) {
        if (body.isEmpty()) return
        entries[key] = Entry(body, clock())
    }

    @Synchronized
    fun invalidate(key: String) {
        entries.remove(key)
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun size(): Int = entries.size

    companion object {
        const val DEFAULT_TTL_MS = 60_000L
        const val DEFAULT_CAPACITY = 8

        fun key(sourceKey: String?, urlid: String): String = sourceKey.orEmpty() + "|" + urlid

        /** 全局单例（上游 SourceRuntimeState.detailCache 模式）：跨详情页实例共享，
         *  否则每次进详情页 SourceViewModel 新建导致缓存永不命中，重复请求源站转圈。 */
        @Volatile
        private var global: DetailMemoryCache? = null

        fun global(): DetailMemoryCache = global ?: synchronized(this) {
            global ?: DetailMemoryCache().also { global = it }
        }
    }
}