package com.github.avbox.osc.tlsfp

import android.util.Log

/**
 * TLS 浏览器指纹客户端。
 *
 * 用 curl-impersonate（Chrome 指纹版）发请求，让 TLS 握手特征与真实 Chrome 一致，
 * 绕过 CDN 对非浏览器客户端的限速/拒绝。
 *
 * 与 OkHttp 的关系：
 *  - **探测/测速**（只要响应头）走这里——TLS 指纹在这里最值钱
 *  - **下载分片**仍走 OkHttp（要并发多连接 + 断点续传，curl easy 接口不适合）
 *    但下载请求的头会带上 Chrome 指纹头（BrowserFingerprint）
 *
 * 若 .so 未编译进 APK（nativeAvailable()==false），全部方法安全降级为不可用，
 * 调用方回退 OkHttp，不影响功能。
 */
object TlsFingerprint {

    private const val TAG = "TlsFp"

    /** 回调：数据分片到达。 */
    fun interface DataSink {
        fun onData(chunk: ByteArray)
    }

    /** 回调：响应头到达（key=小写头名）。 */
    fun interface HeaderSink {
        fun onHeader(name: String, value: String)
    }

    /** 结果。 */
    data class Result(
        val status: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
        val error: String? = null,
    ) {
        val ok: Boolean get() = status in 200..399 && error == null
    }

    @Volatile
    private var available: Boolean = false

    @Volatile
    private var initialized: Boolean = false

    /** 回调桥（native 调 Java）。 */
    private class Callback : TlsFingerprint.DataSink {
        @Volatile var error: String? = null
        val chunks = java.io.ByteArrayOutputStream()
        @Volatile var headers: LinkedHashMap<String, String> = LinkedHashMap()

        override fun onData(chunk: ByteArray) {
            synchronized(chunks) { chunks.write(chunk) }
        }

        fun onError(msg: String) {
            error = msg
        }

        /** native 回调：响应头 */
        fun onHeader(name: String, value: String) {
            synchronized(headers) {
                if (name.equals("content-range", ignoreCase = true) ||
                    name.equals("content-length", ignoreCase = true) ||
                    name.equals("accept-ranges", ignoreCase = true) ||
                    name.equals("content-type", ignoreCase = true)
                ) {
                    headers[name.lowercase()] = value
                }
            }
        }

        fun reset() {
            error = null
            synchronized(chunks) { chunks.reset() }
            synchronized(headers) { headers.clear() }
        }
    }

    private val callback = Callback()

    init {
        available = runCatching { nativeAvailable() }.getOrDefault(false)
        if (available) {
            initialized = runCatching { nativeInit(callback) }.getOrDefault(false)
            if (initialized) {
                Log.i(TAG, "curl-impersonate ready: ${nativeVersion()}")
            } else {
                available = false
            }
        } else {
            Log.i(TAG, "chrome TLS fingerprint unavailable (no prebuilt lib), fallback to OkHttp")
        }
    }

    /** 是否具备真 Chrome TLS 指纹能力。 */
    fun isAvailable(): Boolean = available && initialized

    /**
     * 用 Chrome 指纹发 GET 请求。
     *
     * @param url 目标
     * @param rangeHeader Range 头（可空）
     * @param headers 额外请求头
     * @param mobile 是否移动端指纹
     */
    fun get(
        url: String,
        rangeHeader: String? = null,
        headers: Map<String, String> = emptyMap(),
        mobile: Boolean = true,
    ): Result {
        if (!isAvailable()) return Result(-1, emptyMap(), ByteArray(0), "TLS 指纹不可用")
        callback.reset()
        val arr = headers.entries.map { "${it.key}: ${it.value}" }.toTypedArray()
        val status = runCatching {
            nativeGet(url, "GET", rangeHeader, arr, mobile)
        }.getOrElse {
            return Result(-1, emptyMap(), ByteArray(0), it.message)
        }
        val err = callback.error
        val body = synchronized(callback.chunks) { callback.chunks.toByteArray() }
        val hdrs = synchronized(callback.headers) { LinkedHashMap(callback.headers) }
        if (status < 0) {
            return Result(-1, hdrs, body, err ?: "请求失败")
        }
        return Result(status.toInt(), hdrs, body, err)
    }

    /** 探测（只要响应头，取 Range 0-0 拿总长）。 */
    fun probe(url: String, headers: Map<String, String> = emptyMap(), mobile: Boolean = true): Result {
        return get(url, rangeHeader = "bytes=0-0", headers = headers, mobile = mobile)
    }

    private external fun nativeInit(callback: Any): Boolean
    private external fun nativeGet(
        url: String,
        method: String?,
        rangeHeader: String?,
        headers: Array<String>?,
        mobile: Boolean,
    ): Long
    private external fun nativeAvailable(): Boolean
    private external fun nativeVersion(): String
}
