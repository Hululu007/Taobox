package com.undcover.freedom.pyramid

import com.chaquo.python.PyObject
import com.chaquo.python.Python
import org.json.JSONObject

/**
 * Ghost-Downloader-3 协议内核的 Python 桥接。
 *
 * Python 侧实现见 pyramid/src/python/ghostdl.py（FTP / ed2k / BT磁力 / MPEG-DASH）。
 * 复用 PythonLoader 已初始化的 Python 实例，不重复启动运行时。
 */
object GhostPyBridge {

    private const val TAG = "GhostPy"

    /**
     * 按需初始化 Python 运行时。
     *
     * Python 原本只在爬虫场景懒初始化（pyLoader），下载功能用不到就没初始化过，
     * 导致 FTP/磁力探测永远失败。这里在第一次需要时自己起一个运行时。
     */
    private fun ensureStarted(context: android.content.Context?): Boolean {
        if (runCatching { Python.isStarted() }.getOrDefault(false)) return true
        val app = context ?: com.github.avbox.osc.util.AppContextHolder.context() ?: return false
        return runCatching {
            val platform = com.chaquo.python.android.AndroidPlatform(app)
            com.chaquo.python.Python.start(platform)
            true
        }.getOrElse {
            android.util.Log.w(TAG, "python start failed: ${it.message}")
            false
        }
    }

    /** Python 模块是否可用。 */
    fun available(): Boolean = runCatching {
        if (!Python.isStarted()) return false
        Python.getInstance().getModule("ghostdl")
        true
    }.getOrElse { false }

    /** 确保 Python 就绪（带上下文启动）。 */
    fun ensureAvailable(context: android.content.Context? = null): Boolean {
        if (available()) return true
        if (!ensureStarted(context)) return false
        return available()
    }

    /** 调用 ghostdl 模块的函数，返回字符串结果。 */
    private fun call(func: String, vararg args: Any?): String? = runCatching {
        val module = Python.getInstance().getModule("ghostdl")
        module.callAttr(func, *args).toString()
    }.getOrNull()

    /** 探测资源，返回 JSON 字符串。 */
    fun probe(url: String): String = call("probe", url)
        ?: """{"ok":false,"error":"Python 内核不可用"}"""

    /** 下载资源（同步），返回 JSON 字符串。 */
    fun download(url: String, targetPath: String): String = call("download", url, targetPath)
        ?: """{"ok":false,"error":"Python 内核不可用"}"""

    /** 解析磁力链，返回 JSON 字符串。 */
    fun parseMagnet(url: String): String = call("parse_magnet", url)
        ?: """{}"""

    /** 读 JSON 的 ok 字段。 */
    fun isOk(json: String): Boolean = runCatching {
        JSONObject(json).optBoolean("ok", false)
    }.getOrDefault(false)

    /** 读 JSON 的 error 字段。 */
    fun errorOf(json: String): String? = runCatching {
        val o = JSONObject(json)
        if (o.optBoolean("ok", false)) null
        else o.optString("error").takeIf { it.isNotBlank() } ?: "未知错误"
    }.getOrNull()

    /** 读 JSON 的 size 字段。 */
    fun sizeOf(json: String): Long = runCatching {
        JSONObject(json).optLong("size", -1L)
    }.getOrDefault(-1L)
}
