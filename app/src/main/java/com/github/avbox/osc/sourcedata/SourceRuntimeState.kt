package com.github.avbox.osc.sourcedata

import com.github.avbox.osc.bean.AbsSortXml
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap

object SourceRuntimeState {

    @JvmField
    val sortCache: MutableMap<String, AbsSortXml?> =
        object : LinkedHashMap<String, AbsSortXml?>(5, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AbsSortXml?>): Boolean {
                return size > 5
            }
        }

    @JvmField
    val extendCache: ConcurrentHashMap<String, String> = ConcurrentHashMap()

    @JvmStatic
    fun clearRuntimeCache() {
        synchronized(sortCache) {
            sortCache.clear()
        }
        extendCache.clear()
        // 上游同款：清运行时缓存时一并清详情内存缓存，换订阅/刷新配置后不残留旧源详情
        DetailMemoryCache.global().clear()
    }
}
