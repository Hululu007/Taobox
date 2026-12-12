package com.github.avbox.osc.download.kernel

import com.github.avbox.osc.download.HttpFetch

/**
 * HttpFetch 的公开封装（HttpFetch 内部方法部分非 public，这里统一暴露）。
 */
object HttpFetchProbe {

    /** 取分片长度（HEAD → GET Range 兜底）。 */
    fun length(url: String, headers: Map<String, String>): Long {
        val len = runCatching { HttpFetch.contentLength(url, headers) }.getOrDefault(-1L)
        if (len > 0) return len
        return runCatching { HttpFetch.contentLengthByGet(url, headers) }.getOrDefault(-1L)
    }

    /** 取分片内容。 */
    fun bytes(url: String, headers: Map<String, String>): ByteArray {
        return HttpFetch.bytesHls(url, headers)
    }
}
