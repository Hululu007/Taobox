package com.github.avbox.osc.util.kv

import com.github.avbox.osc.util.kvcodec.KVDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 嵌套容器读取契约（Gson 2.15 实际行为）：
 * raw 是 "\u0001json:" 前缀的 JSON 字符串，裸 HashMap 默认值与注册表路径
 * 都会把内层反序列化成 Map（可直接遍历取值）。此测试锁定该契约，
 * 防后续解码器改动把内层退化成 JsonElement/字符串导致调用方取值崩坏。
 */
class NestedMapDefaultValueTest {

    @Test
    fun rawHashMapDefault_innerIsTraversableMap() {
        val decoder = KVDecoder()
        decoder.setRegistry(KVKeySpec())
        val stored = HashMap<String, HashMap<String, String>>()
        stored["api"] = hashMapOf("site" to "1")
        val raw = decoder.encode(stored)

        val byDefault = decoder.decode("checked_sources_for_search", raw, HashMap<String, HashMap<String, String>>())
        val inner = (byDefault as Map<*, *>)["api"]
        assertTrue("裸 HashMap 默认值下内层必须是可遍历 Map", inner is Map<*, *>)
        assertEquals("内层键值必须完整", "1", (inner as Map<*, *>)["site"])

        val byRegistry = decoder.decode<HashMap<String, HashMap<String, String>>?>(
            "checked_sources_for_search",
            raw,
            null,
        )
        val regInner = (byRegistry as Map<*, *>)["api"]
        assertTrue("走登记表读取时内层必须是可遍历 Map", regInner is Map<*, *>)
        assertEquals("登记表路径键值必须完整", "1", (regInner as Map<*, *>)["site"])
    }
}
