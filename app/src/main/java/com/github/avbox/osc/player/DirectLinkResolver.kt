package com.github.avbox.osc.player

import com.github.avbox.osc.api.ApiConfig
import com.github.avbox.osc.bean.VodInfo
import com.github.avbox.osc.sourcedata.SourceViewModel
import com.github.avbox.osc.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * 独立直链解析：不依赖播放器，单独向源请求一次播放信息，
 * 拿到真实 http 地址后返回。
 *
 * 播放、直链复制、离线缓存各自解析一次，避免共用一个会过期的一次性地址。
 */
object DirectLinkResolver {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    data class Resolved(
        val url: String,
        val headers: Map<String, String>,
    )

    /**
     * 解析某集的真实地址。
     * @param timeoutMs 单次解析超时
     */
    suspend fun resolve(
        vod: VodInfo?,
        playFlag: String? = null,
        playIndex: Int = -1,
        timeoutMs: Long = 15_000L,
    ): Resolved? {
        val info = vod ?: return null
        val flag = playFlag ?: info.playFlag
        val list = info.seriesMap?.get(flag) ?: return null
        val idx = if (playIndex >= 0) playIndex else info.playIndex
        val series = list.getOrNull(idx) ?: return null
        val rawUrl = series.url?.takeIf { it.isNotBlank() } ?: return null
        val sourceKey = info.sourceKey ?: return null

        // 先过 getPlay 拿播放链路地址：series.url 常是静态拼接串/无防盗链头的直链
        // （实测花生专线 series.url 的 mp4 直链 403，而 playerContent 返回带 auth_key 的 m3u8 可用）。
        // 失败/超时才回退 series.url；源返回 parse 页或有 msg 时不回退（避免下到解析页）。
        val vm = SourceViewModel()
        val progressKey = "$sourceKey|${info.id}|$flag|$idx"
        val result = withTimeoutOrNull(timeoutMs) {
            val job = scope.launch {
                runCatching {
                    vm.getPlay(sourceKey, flag, progressKey, rawUrl, null)
                }.onFailure { AppLog.e("DirectLinkResolver", it) }
            }
            val json = runCatching { vm.playResult.flow.first() }.getOrNull()
            job.cancel()
            json
        }
        if (result != null) {
            val viaPlay = parseResult(result, sourceKey)
            if (viaPlay != null && !looksLikeParsePage(viaPlay.url)) return viaPlay
            if (viaPlay == null && parseResultSaidNo(result)) {
                AppLog.i("DirectLinkResolver: source rejected (msg/parse page), no fallback for ${info.name}")
                return null
            }
            // playerContent 失败/空 → 落到 series.url 回退
        } else {
            AppLog.i("DirectLinkResolver timeout for ${info.name} / ${series.name}")
        }

        // 回退：series.url 本身是 http 直链（12-13 版语义：解析失败才回退）
        if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) {
            val hdr = headersOf(sourceKey)
            if (!looksLikeParsePage(rawUrl)) return Resolved(rawUrl, hdr)
        }
        return null
    }

    /** getPlay 结果是「源明确拒绝」（msg 非空或 parse=1）→ 不回退 series.url。 */
    private fun parseResultSaidNo(json: JSONObject): Boolean {
        if (json.optString("msg", "").isNotBlank()) return true
        return json.optString("parse", "0") == "1"
    }

    /**
     * 按 sourceKey/vodId/flag/index 直接解析某集（token 过期刷新用）。
     * 与 [resolve] 同一条 getPlay 链路，但不依赖 VodInfo 对象。
     */
    suspend fun resolveById(
        sourceKey: String,
        vodId: String,
        playFlag: String?,
        playIndex: Int,
        seriesRawUrl: String,
        timeoutMs: Long = 45_000L,
    ): Resolved? {
        if (sourceKey.isBlank() || vodId.isBlank() || seriesRawUrl.isBlank()) return null
        val vm = SourceViewModel()
        val progressKey = "$sourceKey|$vodId|$playFlag|$playIndex"
        val result = withTimeoutOrNull(timeoutMs) {
            val job = scope.launch {
                runCatching {
                    vm.getPlay(sourceKey, playFlag, progressKey, seriesRawUrl, null)
                }.onFailure { AppLog.e("DirectLinkResolver", it) }
            }
            val json = runCatching { vm.playResult.flow.first() }.getOrNull()
            job.cancel()
            json
        }
        if (result == null) {
            AppLog.i("DirectLinkResolver resolveById timeout for $sourceKey/$vodId#$playIndex")
            return null
        }
        return parseResult(result, sourceKey)
    }

    private fun parseResult(json: JSONObject, sourceKey: String): Resolved? {
        val msg = json.optString("msg", "")
        if (msg.isNotBlank()) {
            AppLog.i("DirectLinkResolver source msg: $msg")
            return null
        }
        // parse=1 表示返回的是需要再解析的页面，不是真实媒体地址
        if (json.optString("parse", "0") == "1") {
            AppLog.i("DirectLinkResolver: source returned parse page, not direct link")
            return null
        }
        val playUrl = json.optString("playUrl", "")
        val raw = json.opt("url")
        var url = when (raw) {
            // url 数组两种形态：[地址] 或 [清晰度名, 地址]（一起影视实测）——
            // 取数组里第一个 http 开头的元素，而不是盲取 [0]（可能是'标清'这种名字）
            is JSONArray -> {
                var found = ""
                for (i in 0 until raw.length()) {
                    val v = raw.optString(i, "")
                    if (v.startsWith("http://") || v.startsWith("https://")) {
                        found = v
                        break
                    }
                }
                found
            }
            null -> ""
            else -> raw.toString()
        }
        if (url.startsWith("[")) {
            url = runCatching {
                val arr = JSONArray(url)
                var found = ""
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i, "")
                    if (v.startsWith("http://") || v.startsWith("https://")) {
                        found = v
                        break
                    }
                }
                found
            }.getOrDefault("")
        }
        val combined = playUrl + url
        if (combined.isBlank()) return null
        if (!combined.startsWith("http://") && !combined.startsWith("https://")) {
            AppLog.i("DirectLinkResolver non-http result: ${combined.take(24)}")
            return null
        }
        val headers = HashMap<String, String>()
        // 源站 header 可能是 JSONObject 也可能是 JSON 字符串（花生等源实测是字符串），
        // 只认对象会丢 Referer/UA → 防盗链 CDN 全部 403
        when (val h = json.opt("header")) {
            is JSONObject -> h.keys().forEach { k -> headers[k] = h.optString(k, "") }
            is String -> {
                if (h.isNotBlank()) {
                    runCatching { JSONObject(h) }.getOrNull()?.let { obj ->
                        obj.keys().forEach { k -> headers[k] = obj.optString(k, "") }
                    }
                }
            }
        }
        if (headers.isEmpty()) headers.putAll(headersOf(sourceKey))
        return Resolved(combined, headers)
    }

    private fun headersOf(sourceKey: String?): Map<String, String> =
        runCatching {
            ApiConfig.get().getSource(sourceKey)?.header.orEmpty()
                .filterKeys { com.github.avbox.osc.util.HeaderGuard.isSendable(it, "x") }
        }.getOrElse { emptyMap() }

    /** 明显是解析页而不是媒体文件的地址。 */
    private fun looksLikeParsePage(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.contains(".m3u8") || lower.contains(".mp4") || lower.contains(".ts")) return false
        if (lower.contains(".mpd") || lower.contains(".flv") || lower.contains(".mkv")) return false
        return lower.contains("/parse") || lower.contains("jx=") || lower.contains("/player/")
    }
}
