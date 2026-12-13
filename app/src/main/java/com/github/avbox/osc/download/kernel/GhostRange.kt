package com.github.avbox.osc.download.kernel

/**
 * Ghost-Downloader-3 内核移植：RFC 9110 §14.4 Range 校验。
 *
 * 移植自 Ghost features/http_pack/task.py 的 matchRange()：
 * 严格校验 Content-Range 是否真的覆盖我们请求的字节区间，
 * 防止 CDN 返回错误范围（或忽略 Range 直接给全文）导致文件错乱。
 *
 * Content-Range 格式： "bytes <first>-<last>/<total>"
 * 注意 "bytes" 与数字之间有空格，且斜杠前是区间、斜杠后是总长。
 */
object GhostRange {

    /** 解析出的区间信息。 */
    data class Range(
        val first: Long,
        val last: Long,
        val total: Long?,
    )

    /**
     * 解析 Content-Range 头。
     * 格式容忍两种写法：
     *   "bytes 0-1/12345"   （标准）
     *   "bytes=0-1" / "0-1/12345"（少数源的非标准写法）
     */
    fun parse(contentRange: String?): Range? {
        if (contentRange.isNullOrBlank()) return null
        var s = contentRange.trim()
        // 去掉单位前缀（"bytes " / "bytes="）
        if (s.startsWith("bytes", ignoreCase = true)) {
            s = s.substring(5).trimStart(' ', '=')
        }
        // 斜杠前是区间，斜杠后是总长
        val slash = s.indexOf('/')
        if (slash < 0) return null
        val span = s.substring(0, slash).trim()
        val sizePart = s.substring(slash + 1).trim()
        val dash = span.indexOf('-')
        if (dash <= 0) return null
        val first = span.substring(0, dash).trim().toLongOrNull() ?: return null
        val lastRaw = span.substring(dash + 1).trim()
        // 末尾可能是 "*"（总长未知）
        val last = lastRaw.toLongOrNull() ?: Long.MAX_VALUE
        val total = if (sizePart == "*") null else sizePart.toLongOrNull()
        if (total != null && total <= 0) return null
        return Range(first, last, total)
    }

    /** 校验 Content-Range 是否匹配我们请求的 [start, end]。total 为 null 表示未知总长。 */
    fun matchRange(
        contentRange: String?,
        start: Long,
        end: Long,
        total: Long?,
    ): Boolean {
        val r = parse(contentRange) ?: return false
        if (r.first != start) return false
        if (r.last != Long.MAX_VALUE && (r.last < r.first || r.last > end)) return false
        if (total != null && r.total != null && r.total != total) return false
        return true
    }

    /**
     * 校验 Content-Range 的起始字节是否等于我们请求的位置。
     * 用于开放区间请求（bytes=N-），此时末尾由服务端决定，无法严格比对。
     */
    fun matchStart(contentRange: String?, start: Long): Boolean {
        val r = parse(contentRange) ?: return false
        return r.first == start
    }

    /** 解析 Content-Range 的首字节。 */
    fun parseFirst(contentRange: String?): Long? = parse(contentRange)?.first

    /** 从 Content-Range 解析总长度，形如 "bytes 0-1/12345" → 12345。 */
    fun parseTotal(contentRange: String?): Long? = parse(contentRange)?.total

    /** 从 Content-Range 解析本次返回的字节数，形如 "bytes 0-1/12345" → 2。 */
    fun parseLength(contentRange: String?): Long? {
        val r = parse(contentRange) ?: return null
        if (r.last == Long.MAX_VALUE) return null
        return r.last - r.first + 1
    }
}
