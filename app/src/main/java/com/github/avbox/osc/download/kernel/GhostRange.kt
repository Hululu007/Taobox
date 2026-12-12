package com.github.avbox.osc.download.kernel

/**
 * Ghost-Downloader-3 内核移植：RFC 9110 §14.4 Range 校验。
 *
 * 移植自 Ghost features/http_pack/task.py 的 matchRange()：
 * 严格校验 Content-Range 是否真的覆盖我们请求的字节区间，
 * 防止 CDN 返回错误范围（或忽略 Range 直接给全文）导致文件错乱。
 */
object GhostRange {

    /** 校验 Content-Range 头是否匹配请求的 [start, end]。total 为 null 表示未知总长。 */
    fun matchRange(
        contentRange: String?,
        start: Long,
        end: Long,
        total: Long?,
    ): Boolean {
        if (contentRange.isNullOrBlank()) return false
        val raw = contentRange.trim()
        // bytes <first>-<last>/<size>
        val slash = raw.indexOf('/')
        if (slash <= 0) return false
        val unit = raw.substring(0, slash).trim()
        if (!unit.equals("bytes", ignoreCase = true)) return false
        val spec = raw.substring(slash + 1).trim()
        val sizePart = spec.substringAfter('/', "")
        val span = spec.substringBefore('/')
        val dash = span.indexOf('-')
        if (dash <= 0) return false
        val first = span.substring(0, dash).trim().toLongOrNull() ?: return false
        val last = span.substring(dash + 1).trim().toLongOrNull() ?: return false
        val size = sizePart.toLongOrNull()

        if (first != start) return false
        if (last < first || last > end) return false
        if (total != null && size != null && size != total) return false
        return true
    }

    /**
     * 校验 Content-Range 的起始字节是否等于我们请求的位置。
     * 用于开放区间请求（bytes=N-），此时末尾由服务端决定，无法严格比对。
     */
    fun matchStart(contentRange: String?, start: Long): Boolean {
        if (contentRange.isNullOrBlank()) return false
        val slash = contentRange.indexOf('/')
        if (slash <= 0) return false
        val unit = contentRange.substring(0, slash).trim()
        if (!unit.equals("bytes", ignoreCase = true)) return false
        val span = contentRange.substring(slash + 1).substringBefore('/').trim()
        val dash = span.indexOf('-')
        if (dash <= 0) return false
        val first = span.substring(0, dash).trim().toLongOrNull() ?: return false
        return first == start
    }

    /** 从 Content-Range 解析总长度，形如 "bytes 0-1/12345"。 */
    fun parseTotal(contentRange: String?): Long? {
        if (contentRange.isNullOrBlank()) return null
        val slash = contentRange.indexOf('/')
        if (slash <= 0) return null
        return contentRange.substring(slash + 1).trim().toLongOrNull()
    }

    /** 从 Content-Range 解析本次返回的字节数，形如 "bytes 0-1/12345" → 2。 */
    fun parseLength(contentRange: String?): Long? {
        if (contentRange.isNullOrBlank()) return null
        val slash = contentRange.indexOf('/')
        if (slash <= 0) return null
        val span = contentRange.substring(0, slash).substringAfter(' ').trim()
        val dash = span.indexOf('-')
        if (dash <= 0) return null
        val first = span.substring(0, dash).trim().toLongOrNull() ?: return null
        val last = span.substring(dash + 1).trim().toLongOrNull() ?: return null
        return last - first + 1
    }
}
