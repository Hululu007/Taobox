package com.github.avbox.osc.download.kernel

/**
 * Ghost-Downloader-3 内核移植：永久错误判定。
 *
 * 移植自 Ghost features/http_pack/task.py 的 PERMANENT_STATUS：
 * 这些 HTTP 状态码重试无意义（源本身不允许），立刻失败，
 * 不浪费 5 次重试 + 退避等待。
 */
object GhostErrors {

    /** 永久失败的状态码：重试也不会变好。 */
    private val PERMANENT_STATUS = setOf(400, 401, 403, 404, 405, 410, 451)

    /** 判定该状态码是否为永久错误。 */
    fun isPermanent(code: Int): Boolean = code in PERMANENT_STATUS

    /** 从异常消息里解析 HTTP 状态码（形如 "http 404 for ..."）。 */
    fun codeOf(message: String?): Int? {
        if (message.isNullOrBlank()) return null
        val idx = message.indexOf("http ", ignoreCase = true)
        if (idx < 0) return null
        val rest = message.substring(idx + 5).trimStart()
        val digits = rest.takeWhile { it.isDigit() }
        return digits.toIntOrNull()
    }

    /** 异常是否为永久错误（不可重试）。 */
    fun isPermanentError(message: String?): Boolean {
        val code = codeOf(message) ?: return false
        return isPermanent(code)
    }
}
