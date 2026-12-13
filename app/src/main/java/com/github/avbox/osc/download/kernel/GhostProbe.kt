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
            // 复用 App 的代理规则，探测/测速与实际下载走同一链路
            .proxySelector(com.github.avbox.osc.net.HttpClients.proxySelector())
            .proxyAuthenticator(com.github.avbox.osc.net.HttpClients.proxyAuthenticator())
            // DNS：IPv4 优先（IPv6 兜底），复用项目的 hosts 映射 + DoH 解析链
            .dns(com.github.avbox.osc.net.CachingDns.Ipv4First(appDns()))
            .build()
    }

    /**
     * 探测链接（严格对齐 Ghost-Downloader-3 的 http_pack/probe 实现）。
     *
     * Ghost 的关键做法（我们之前做错的地方）：
     *  - **只用 GET，从不发 HEAD**：很多源/CDN 不支持 HEAD，HEAD 返回 405/501 就探不到大小
     *  - **探测用 Range: bytes=1-1**（不是 0-0），这样即使服务端忽略 Range 也能从
     *    Content-Length 拿到总长
     *  - **GET 会跟随 302 跳到底**，所以跳来跳去的源也能探到大小（我们之前用 HEAD 探不到）
     *  - 探测到 206 + content-range → 支持断点续传
     *  - 服务端返回 200 且长度为 1/unknown → 再试 bytes=0-0 兜底
     */
    suspend fun probe(url: String, headers: Map<String, String> = emptyMap()): Result = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext Result(ok = false, error = "空链接")
        val protocol = detectProtocol(url)

        // 1) HLS / DASH → 清单解析（必须排在非HTTP分支之前，
        //    否则 hls/dash 会被当成磁力/FTP 丢给 Python 内核）
        if (protocol == "hls") {
            return@withContext probeHls(url, headers)
        }
        if (protocol == "dash") {
            return@withContext probeDash(url, headers)
        }
        // 2) 其余非 HTTP 协议（磁力/FTP/ed2k）→ Python 内核
        if (protocol != "http" && protocol != "https") {
            return@withContext probeViaPython(url, protocol)
        }

        val host = hostOf(url)
        val preset = GhostIdentity.presetFor(host)
        // 浏览器指纹 + 身份预设 + 源站头，与下载走同一套头
        val reqHeaders = BrowserFingerprint.applyTo(headers, mobile = true, identity = preset)
            .toMutableMap()

        // 3) 探测请求（GET + Range: bytes=1-1，followRedirects 会跟完 302）
        val first = requestProbe(url, reqHeaders, "bytes=1-1")
        if (first == null) {
            // 连第一次都失败 → 采样估算兜底
            return@withContext estimateBySampling(url, reqHeaders, protocol)
        }
        var (status, respHeaders, finalUrl) = first

        var size = GhostRange.parseTotal(respHeaders["content-range"]) ?: -1L
        var supportsRange = (status == 206 && respHeaders.containsKey("content-range"))

        if (!supportsRange) {
            // 服务端忽略了 Range → 从 Content-Length 取总长
            size = respHeaders["content-length"]?.trim()?.toLongOrNull() ?: -1L
            if (status == 200 && (size <= 0 || size == 1L)) {
                // 再试 bytes=0-0 兜底（Ghost 的回退逻辑）
                val fb = requestProbe(url, reqHeaders, "bytes=0-0")
                if (fb != null) {
                    val (fbStatus, fbHeaders, _) = fb
                    val fbSize = GhostRange.parseTotal(fbHeaders["content-range"]) ?: -1L
                    if (fbStatus == 206 && fbHeaders.containsKey("content-range")) {
                        size = fbSize
                        supportsRange = true
                    } else {
                        if (size <= 0) {
                            size = fbHeaders["content-length"]?.trim()?.toLongOrNull() ?: -1L
                        }
                    }
                }
            }
        }
        if (size <= 0) size = -1L

        val name = parseName(respHeaders["content-disposition"]) ?: guessName(finalUrl)
        val result = Result(
            ok = true,
            size = size,
            supportsRange = supportsRange,
            fileName = name,
            contentType = respHeaders["content-type"],
            protocol = protocol,
        )
        // 仍探不到大小 → 采样估算（有些流式源不给 Content-Length）
        if (result.size <= 0) {
            val est = estimateBySampling(url, reqHeaders, protocol)
            return@withContext est.copy(
                fileName = result.fileName,
                contentType = result.contentType,
                supportsRange = result.supportsRange || est.supportsRange,
            )
        }
        result
    }

    /**
     * 探测请求：GET + Range。
     *
     * 优先走 TLS 指纹通道（curl-impersonate）：真 Chrome 握手特征，
     * 有些 CDN 对普通 OkHttp 握手限速或直接拒绝，只有指纹通道能探到。
     * 指纹不可用时自动回退 OkHttp。
     *
     * @return (状态码, 响应头map(小写键), 最终URL)；失败返回 null
     */
    private fun requestProbe(
        url: String,
        reqHeaders: Map<String, String>,
        range: String,
    ): Triple<Int, Map<String, String>, String>? {
        // 1) TLS 指纹通道（真 Chrome 握手）
        val fp = requestViaFingerprint(url, reqHeaders, range)
        if (fp != null) return fp
        // 2) 回退 OkHttp
        return runCatching {
            val req = okhttp3.Request.Builder().url(url)
            reqHeaders.forEach { (k, v) -> req.header(k, v) }
            req.header("Accept-Encoding", "identity")
            req.header("Range", range)
            client.newCall(req.build()).execute().use { resp ->
                if (resp.code !in setOf(200, 206, 416)) return@runCatching null
                val map = HashMap<String, String>()
                resp.headers.names().forEach { name ->
                    resp.headers[name]?.let { map[name.lowercase()] = it }
                }
                Triple(resp.code, map, resp.request.url.toString())
            }
        }.getOrNull()
    }

    /**
     * 用 TLS 指纹通道探测（curl-impersonate）。
     * 指纹不可用或失败时返回 null，调用方回退 OkHttp。
     *
     * 指纹通道默认关闭：自编译的 curl/BoringSSL 与部分 CDN 握手不兼容
     * （实测 SSLHandshakeException: connection closed），会把本来能下的源搞坏。
     * 它是增强项，需要时在设置里显式开启。
     */
    private fun requestViaFingerprint(
        url: String,
        reqHeaders: Map<String, String>,
        range: String,
    ): Triple<Int, Map<String, String>, String>? {
        if (!com.github.avbox.osc.download.kernel.GhostConfig.fingerprintEnabled) return null
        if (!com.github.avbox.osc.tlsfp.TlsFingerprint.isAvailable()) return null
        return runCatching {
            val r = com.github.avbox.osc.tlsfp.TlsFingerprint.get(
                url = url,
                rangeHeader = range,
                headers = reqHeaders,
                mobile = true,
            )
            if (!r.ok) {
                null
            } else {
                Triple(r.status, r.headers, url)
            }
        }.getOrNull()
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
                    return@runCatching Result(ok = false, error = "HTTP ${resp.code}")
                }
                val body = resp.body ?: return@runCatching Result(ok = false, error = "空响应")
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
        // Python 运行时按需初始化（原本只在爬虫场景初始化，下载用不到就没起过）
        if (!GhostPython.ensureAvailable()) {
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
        val host = hostOf(url)
        val preset = GhostIdentity.presetFor(host)
        // 浏览器指纹 + 身份预设 + 源站头，与下载走同一套头
        val reqHeaders = BrowserFingerprint.applyTo(headers, mobile = true, identity = preset)
            .toMutableMap()

        runCatching {
            val req = okhttp3.Request.Builder().url(url)
            reqHeaders.forEach { (k, v) -> req.header(k, v) }
            req.header("Range", "bytes=0-${sampleBytes - 1}")
            val t0 = System.currentTimeMillis()
            var read = 0L
            client.newCall(req.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@runCatching SpeedResult(ok = false, error = "HTTP ${resp.code}")
                }
                val body = resp.body ?: return@runCatching SpeedResult(ok = false, error = "空响应")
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
            // m3u8 可能带查询参数（?token=xxx），也可能在路径里
            u.contains("m3u8") -> "hls"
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

    /** 项目的 DNS 链（hosts 映射 + DoH），取不到时退回系统 DNS。 */
    private fun appDns(): okhttp3.Dns =
        (com.github.avbox.osc.net.HttpClients.itvClient()?.dns) ?: okhttp3.Dns.SYSTEM

    /** 取 host。 */
    private fun hostOf(url: String): String? = runCatching {
        url.toHttpUrlOrNull()?.host
    }.getOrNull()
}
