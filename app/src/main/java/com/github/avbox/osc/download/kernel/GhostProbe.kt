package com.github.avbox.osc.download.kernel

import com.github.avbox.osc.util.DiagLog
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * 统一的链接探测与测速服务。
 *
 * 解决现状问题：
 *  - 不同源有的能探大小、有的探不出来（有的走 HEAD、有的走 GET Range、有的根本不支持）
 *  - 有的能测速、有的不能（测速标准不统一）
 *
 * 策略（按 Ghost 的思路，逐级降级，每级都有明确回退）：
 *  1. HEAD + Accept-Ranges → 直接拿 Content-Length
 *  2. HEAD 不支持(405/501) → GET Range: bytes=0-0 → 从 Content-Range 取总长
 *  3. 都不支持 → 读一段数据估算（下载首块，累加估算）
 *  4. HLS/DASH → 走清单解析，拿分片数与时长估算
 *  5. 非 HTTP 协议(ftp/ed2k/bt) → 走 Python 内核探测
 *
 * 测速统一为：取前 N MB（默认 8MB）计速，超时即停，返回 KB/s 与是否支持断点。
 */
object GhostProbe {

    private const val TAG = "GhostProbe"

    /** 探测结果。 */
    data class Result(
        /** 是否探测成功。 */
        val ok: Boolean,
        /** 文件总大小，-1 表示未知。 */
        val size: Long = -1L,
        /** 是否支持 Range 断点续传。 */
        val supportsRange: Boolean = false,
        /** 文件名（从 Content-Disposition 或 URL 推断）。 */
        val fileName: String? = null,
        /** 内容类型。 */
        val contentType: String? = null,
        /** 探测到的实际协议（http/https/ftp/magnet/dash/hls）。 */
        val protocol: String = "http",
        /** 失败原因。 */
        val error: String? = null,
        /** HLS/DASH 的分片数。 */
        val segments: Int = 0,
        /** HLS/DASH 的时长（秒）。 */
        val durationSec: Double = 0.0,
    )

    /** 测速结果。 */
    data class SpeedResult(
        /** 是否成功。 */
        val ok: Boolean,
        /** 速度（字节/秒）。 */
        val bytesPerSec: Long = 0L,
        /** 实际下载字节数。 */
        val sampled: Long = 0L,
        /** 耗时（毫秒）。 */
        val elapsedMs: Long = 0L,
        /** 失败原因。 */
        val error: String? = null,
    )

    private val client by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * 探测链接。
     *
     * @param url 待探测链接
     * @param headers 附加请求头（源站 header）
     */
    suspend fun probe(url: String, headers: Map<String, String> = emptyMap()): Result = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext Result(ok = false, error = "空链接")
        val protocol = detectProtocol(url)

        // 1) 非 HTTP 协议 → Python 内核
        if (protocol != "http" && protocol != "https") {
            return@withContext probeViaPython(url, protocol)
        }

        // 2) HLS / DASH → 清单解析
        if (protocol == "hls") {
            return@withContext probeHls(url, headers)
        }
        if (protocol == "dash") {
            return@withContext probeDash(url, headers)
        }

        val effective = GhostIdentity.apply(headers, hostOf(url))
        val reqHeaders = effective.second.toMutableMap()
        effective.first?.let { reqHeaders["User-Agent"] = it }

        // 3) HEAD
        runCatching {
            val req = okhttp3.Request.Builder().url(url).head()
            reqHeaders.forEach { (k, v) -> req.header(k, v) }
            client.newCall(req.build()).execute().use { resp ->
                if (resp.isSuccessful) {
                    val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val ranges = resp.header("Accept-Ranges")?.contains("bytes") == true ||
                        resp.code == 206
                    val name = resp.header("Content-Disposition")?.let { parseName(it) }
                    if (len > 0) {
                        return@withContext Result(
                            ok = true,
                            size = len,
                            supportsRange = ranges,
                            fileName = name ?: guessName(url),
                            contentType = resp.header("Content-Type"),
                            protocol = protocol,
                        )
                    }
                }
            }
        }.getOrNull()

        // 4) GET Range: bytes=0-0 探测
        runCatching {
            val req = okhttp3.Request.Builder().url(url)
            reqHeaders.forEach { (k, v) -> req.header(k, v) }
            req.header("Range", "bytes=0-0")
            client.newCall(req.build()).execute().use { resp ->
                val cr = resp.header("Content-Range")
                val total = GhostRange.parseTotal(cr)
                if (resp.code == 206 && total != null && total > 0) {
                    return@withContext Result(
                        ok = true,
                        size = total,
                        supportsRange = true,
                        fileName = parseName(resp.header("Content-Disposition")) ?: guessName(url),
                        contentType = resp.header("Content-Type"),
                        protocol = protocol,
                    )
                }
                // 没有 Range 支持但有 Content-Length（服务端忽略 Range 直接给全文）
                val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                if (len > 0) {
                    return@withContext Result(
                        ok = true,
                        size = len,
                        supportsRange = false,
                        fileName = parseName(resp.header("Content-Disposition")) ?: guessName(url),
                        contentType = resp.header("Content-Type"),
                        protocol = protocol,
                    )
                }
            }
        }.getOrNull()

        // 5) 兜底：读首块估算（服务端连 Content-Length 都不给）
        estimateBySampling(url, reqHeaders, protocol)
    }

    /** 读首块估算大小。 */
    private fun estimateBySampling(
        url: String,
        reqHeaders: Map<String, String>,
        protocol: String,
    ): Result {
        return runCatching {
            val req = okhttp3.Request.Builder().url(url)
            reqHeaders.forEach { (k, v) -> req.header(k, v) }
            req.header("Range", "bytes=0-1048575")
            client.newCall(req.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result(ok = false, error = "HTTP ${resp.code}")
                }
                val body = resp.body ?: return@withContext Result(ok = false, error = "空响应")
                var total = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                var read = 0L
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (read < 1024L * 1024L) {
                        val n = input.read(buf)
                        if (n == -1) break
                        read += n
                    }
                }
                // 服务端忽略 Range：读多少就是多少，用 Content-Length 兜底
                if (total < 0) total = read
                Result(
                    ok = true,
                    size = total,
                    supportsRange = resp.code == 206,
                    fileName = guessName(url),
                    contentType = resp.header("Content-Type"),
                    protocol = protocol,
                )
            }
        }.getOrElse { Result(ok = false, error = it.message) }
    }

    /** HLS 清单探测：分片数 + 时长。 */
    private fun probeHls(url: String, headers: Map<String, String>): Result {
        return runCatching {
            val hls = com.github.avbox.osc.download.HlsDownloader(headers)
            val playlist = hls.parse(url)
            val dur = playlist.totalDurationSec
            val estimate = hls.probeVideoTotalBytes(playlist)
            Result(
                ok = true,
                size = if (estimate > 0) estimate else -1L,
                supportsRange = false,
                fileName = guessName(url),
                protocol = "hls",
                segments = playlist.segments.size,
                durationSec = dur,
            )
        }.getOrElse { Result(ok = false, error = it.message, protocol = "hls") }
    }

    /** DASH 清单探测（走 Python 内核）。 */
    private fun probeDash(url: String, headers: Map<String, String>): Result {
        val json = GhostPython.probe(url)
        return runCatching {
            val o = org.json.JSONObject(json)
            if (!o.optBoolean("ok", false)) {
                Result(ok = false, error = o.optString("error", "MPD 解析失败"), protocol = "dash")
            } else {
                Result(
                    ok = true,
                    size = o.optLong("size", -1L),
                    supportsRange = false,
                    fileName = guessName(url),
                    protocol = "dash",
                    segments = o.optJSONArray("segments")?.length() ?: 0,
                    durationSec = o.optDouble("duration", 0.0),
                )
            }
        }.getOrElse { Result(ok = false, error = it.message, protocol = "dash") }
    }

    /** 非 HTTP 协议探测（Python 内核）。 */
    private fun probeViaPython(url: String, protocol: String): Result {
        if (!GhostPython.available()) {
            return Result(ok = false, error = "Python 内核不可用", protocol = protocol)
        }
        val json = GhostPython.probe(url)
        return runCatching {
            val o = org.json.JSONObject(json)
            if (!o.optBoolean("ok", false)) {
                Result(ok = false, error = o.optString("error", "探测失败"), protocol = protocol)
            } else {
                Result(
                    ok = true,
                    size = o.optLong("size", -1L),
                    supportsRange = false,
                    fileName = o.optString("name").takeIf { it.isNotBlank() } ?: guessName(url),
                    protocol = protocol,
                )
            }
        }.getOrElse { Result(ok = false, error = it.message, protocol = protocol) }
    }

    /**
     * 测速：下载前 N MB 算速度。
     *
     * @param url 链接
     * @param headers 附加请求头
     * @param sampleBytes 采样字节数（默认 8MB）
     * @param timeoutMs 超时（默认 15s）
     */
    suspend fun speed(
        url: String,
        headers: Map<String, String> = emptyMap(),
        sampleBytes: Long = 8L * 1024 * 1024,
        timeoutMs: Long = 15_000L,
    ): SpeedResult = withContext(Dispatchers.IO) {
        val protocol = detectProtocol(url)
        if (protocol != "http" && protocol != "https") {
            return@withContext SpeedResult(ok = false, error = "$protocol 协议不支持测速")
        }
        val effective = GhostIdentity.apply(headers, hostOf(url))
        val reqHeaders = effective.second.toMutableMap()
        effective.first?.let { reqHeaders["User-Agent"] = it }

        runCatching {
            val req = okhttp3.Request.Builder().url(url)
            reqHeaders.forEach { (k, v) -> req.header(k, v) }
            req.header("Range", "bytes=0-${sampleBytes - 1}")
            val t0 = System.currentTimeMillis()
            var read = 0L
            client.newCall(req.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext SpeedResult(ok = false, error = "HTTP ${resp.code}")
                }
                val body = resp.body ?: return@withContext SpeedResult(ok = false, error = "空响应")
                body.byteStream().use { input ->
                    read = readLimited(input, sampleBytes, t0, timeoutMs)
                }
            }
            val elapsed = System.currentTimeMillis() - t0
            if (read <= 0 || elapsed <= 0) {
                SpeedResult(ok = false, sampled = read, elapsedMs = elapsed, error = "未读到数据")
            } else {
                SpeedResult(
                    ok = true,
                    bytesPerSec = read * 1000L / elapsed,
                    sampled = read,
                    elapsedMs = elapsed,
                )
            }
        }.getOrElse { SpeedResult(ok = false, error = it.message) }
    }

    /** 读取指定字节数或直到超时。 */
    private fun readLimited(input: InputStream, limit: Long, t0: Long, timeoutMs: Long): Long {
        val buf = ByteArray(64 * 1024)
        var read = 0L
        while (read < limit) {
            if (System.currentTimeMillis() - t0 > timeoutMs) break
            val n = input.read(buf)
            if (n == -1) break
            read += n
        }
        return read
    }

    /** 判定协议。 */
    fun detectProtocol(url: String): String {
        val u = url.trim().lowercase()
        return when {
            u.startsWith("magnet:") -> "magnet"
            u.startsWith("ftp://") -> "ftp"
            u.contains("urn:ed2k") -> "ed2k"
            u.contains(".mpd") -> "dash"
            u.contains(".m3u8") -> "hls"
            u.startsWith("http://") || u.startsWith("https://") -> "http"
            else -> "http"
        }
    }

    /** 从 Content-Disposition 解析文件名。 */
    private fun parseName(disposition: String?): String? {
        if (disposition.isNullOrBlank()) return null
        val star = Regex("filename\\*=\\s*[^']*''([^;]+)", RegexOption.IGNORE_CASE).find(disposition)
        if (star != null) return star.groupValues[1].trim()
        val plain = Regex("filename=\\s*\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(disposition)
        return plain?.groupValues?.get(1)?.trim()
    }

    /** 从 URL 猜文件名。 */
    fun guessName(url: String): String {
        val path = url.substringBefore('?').substringBefore('#')
        val last = path.substringAfterLast('/')
        return if (last.isNotBlank() && last.contains('.')) last else "video"
    }

    /** 取 host。 */
    private fun hostOf(url: String): String? = runCatching {
        okhttp3.HttpUrl.Companion.toHttpUrlOrNull(url)?.host
    }.getOrNull()
}
