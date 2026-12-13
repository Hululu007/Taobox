package com.github.avbox.osc.download.kernel

import com.github.avbox.osc.util.DiagLog

/**
 * Ghost 协议内核的 Kotlin 桥接（通过 Chaquopy 调 Python 侧 ghostdl.py）。
 *
 * Python 侧实现了：FTP / ed2k 解析 / BT(磁力+torrent)元数据 / MPEG-DASH 清单。
 * 完整 BT peer 下载与 ed2k 服务器连接需要额外节点列表，未内置（返回明确失败）。
 */
object GhostPython {

    private const val TAG = "GhostPy"

    /** Python 模块是否可用。 */
    fun available(): Boolean = com.undcover.freedom.pyramid.GhostPyBridge.available()

    /** 确保 Python 就绪（按需启动运行时）。 */
    fun ensureAvailable(context: android.content.Context? = null): Boolean =
        com.undcover.freedom.pyramid.GhostPyBridge.ensureAvailable(context)

    /** 探测资源，返回 JSON 字符串。 */
    fun probe(url: String): String = com.undcover.freedom.pyramid.GhostPyBridge.probe(url)

    /** 下载资源（同步阻塞），返回 JSON 字符串。 */
    fun download(url: String, target: java.io.File): String {
        target.parentFile?.mkdirs()
        return com.undcover.freedom.pyramid.GhostPyBridge.download(url, target.absolutePath)
    }

    /** 解析磁力链，返回 JSON 字符串。 */
    fun parseMagnet(url: String): String = com.undcover.freedom.pyramid.GhostPyBridge.parseMagnet(url)

    /** 从 JSON 字符串读 ok 字段。 */
    fun isOk(json: String): Boolean = com.undcover.freedom.pyramid.GhostPyBridge.isOk(json)

    /** 从 JSON 字符串读 error 字段。 */
    fun errorOf(json: String): String? = com.undcover.freedom.pyramid.GhostPyBridge.errorOf(json)

    /** 从 JSON 字符串读 size 字段。 */
    fun sizeOf(json: String): Long = com.undcover.freedom.pyramid.GhostPyBridge.sizeOf(json)
}
