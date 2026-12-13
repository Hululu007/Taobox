package com.github.avbox.osc.download.kernel

import okhttp3.Request

/**
 * 浏览器指纹（请求头层）。
 *
 * 来源：curl-impersonate 的 chrome/curl_chrome99_android 包装脚本
 * （https://github.com/lwthiker/curl-impersonate）——它把 Chrome 99 Android 的
 * 完整 header 集固定下来，正是 Cloudflare 等机器人检查会看的那些头。
 *
 * TLS 层的 JA3/JA4 指纹改不了（OkHttp 用 Conscrypt，握手特征写死），
 * 但 header 层是最常被检查、也最容易被绕过的一层——补齐后请求在服务端
 * 看起来和 Chrome 99 Android 一致。
 *
 * 注意：TLS 指纹仍与真 Chrome 不同，遇到强 TLS 指纹校验的站点还是会被识别，
 * 那需要 NDK 编译 BoringSSL（curl-impersonate）才能解决。
 */
object BrowserFingerprint {

    /** Chrome 99 Android 的 UA（curl-impersonate 的 android 变体用的就是这个）。 */
    const val CHROME99_ANDROID_UA =
        "Mozilla/5.0 (Linux; Android 12; Pixel 6) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/99.0.4844.58 Mobile Safari/537.36"

    /** Chrome 99 Windows 的 UA（桌面源用）。 */
    const val CHROME99_WINDOWS_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/99.0.4844.58 Safari/537.36"

    /** Chrome 99 的 sec-ch-ua 头（客户端提示，CDN 判断浏览器版本靠它）。 */
    private const val SEC_CH_UA_CHROME99 =
        "\" Not A;Brand\";v=\"99\", \"Chromium\";v=\"99\", \"Google Chrome\";v=\"99\""

    /** Chrome 99 的 cipher 列表（TLS 层用不到，这里记录以便将来 NDK 方案对齐）。 */
    const val CHROME99_CIPHERS =
        "TLS_AES_128_GCM_SHA256,TLS_AES_256_GCM_SHA384,TLS_CHACHA20_POLY1305_SHA256," +
            "ECDHE-ECDSA-AES128-GCM-SHA256,ECDHE-RSA-AES128-GCM-SHA256," +
            "ECDHE-ECDSA-AES256-GCM-SHA384,ECDHE-RSA-AES256-GCM-SHA384," +
            "ECDHE-ECDSA-CHACHA20-POLY1305,ECDHE-RSA-CHACHA20-POLY1305," +
            "ECDHE-RSA-AES128-SHA,ECDHE-RSA-AES256-SHA,AES128-GCM-SHA256,AES256-GCM-SHA384," +
            "AES128-SHA,AES256-SHA"

    /**
     * 移动端 Chrome 的完整请求头（与 curl-impersonate 的 android 脚本一致）。
     * 用于让 CDN 看到的是"像浏览器的请求"而不是"像 App 的请求"。
     */
    fun mobileChromeHeaders(): Map<String, String> = linkedMapOf(
        "sec-ch-ua" to SEC_CH_UA_CHROME99,
        "sec-ch-ua-mobile" to "?1",
        "sec-ch-ua-platform" to "\"Android\"",
        "Upgrade-Insecure-Requests" to "1",
        "User-Agent" to CHROME99_ANDROID_UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.9",
        "Sec-Fetch-Site" to "none",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-User" to "?1",
        "Sec-Fetch-Dest" to "document",
        "Accept-Encoding" to "gzip, deflate, br",
        "Accept-Language" to "en-US,en;q=0.9",
    )

    /** 桌面 Chrome 的请求头。 */
    fun desktopChromeHeaders(): Map<String, String> = linkedMapOf(
        "sec-ch-ua" to SEC_CH_UA_CHROME99,
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"Windows\"",
        "Upgrade-Insecure-Requests" to "1",
        "User-Agent" to CHROME99_WINDOWS_UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.9",
        "Sec-Fetch-Site" to "none",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-User" to "?1",
        "Sec-Fetch-Dest" to "document",
        "Accept-Encoding" to "gzip, deflate, br",
        "Accept-Language" to "en-US,en;q=0.9",
    )

    /** 下载请求（XHR/fetch 语义）该用的头——比 document 更像真实下载请求。 */
    fun downloadChromeHeaders(mobile: Boolean = true): Map<String, String> {
        val base = if (mobile) mobileChromeHeaders() else desktopChromeHeaders()
        return base.toMutableMap().apply {
            this["Sec-Fetch-Site"] = "same-origin"
            this["Sec-Fetch-Mode"] = "cors"
            this["Sec-Fetch-Dest"] = "empty"
            remove("Upgrade-Insecure-Requests")
            remove("Sec-Fetch-User")
        }
    }

    /**
     * 把浏览器指纹头合并进请求头。
     *
     * 优先级（高→低）：
     *  1. 源站自带 header（含源站指定的 UA）—— 最高，源站说了算
     *  2. 身份预设里用户为该站配的 UA / Referer
     *  3. Chrome 指纹底子
     *
     * 关键：源站指定了 UA（如 Chrome 97 WebView）时，绝不能再叠 Chrome 99 的
     * sec-ch-ua —— 两者矛盾会被 CDN 判定为异常，直接断 TLS 握手
     * （实测 SSLHandshakeException: connection closed）。
     * 所以只要源站给了 UA，就完全不加 sec-ch-ua 系列头。
     */
    fun applyTo(
        base: Map<String, String>,
        mobile: Boolean = true,
        identity: GhostIdentity.Preset? = null,
    ): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        // 1) 源站头（优先，且保留其 UA）
        base.forEach { (k, v) ->
            // Accept-Encoding 由 OkHttp 自己处理（自动 gzip），别手写 br（我们不解 br）
            if (k.equals("Accept-Encoding", ignoreCase = true)) return@forEach
            out[k] = v
        }
        val sourceUa = base.keys.firstOrNull { it.equals("User-Agent", ignoreCase = true) }

        // 2) 身份预设（用户为该站配的）
        //    源站已给 UA 时，预设的 UA 不能覆盖它 —— 源站指定 Chrome 97 WebView，
        //    被换成 Chrome 99 就与 sec-ch-ua 矛盾，CDN 判定异常直接断 TLS 握手。
        identity?.let { p ->
            if (sourceUa == null) p.ua?.let { out["User-Agent"] = it }
            p.headers.forEach { (k, v) ->
                // 源站自己给的 Referer/Origin 优先
                if (out.keys.any { it.equals(k, ignoreCase = true) }) return@forEach
                out[k] = v
            }
        }

        // 3) Chrome 指纹底子（只在没有任何 UA 时补齐）
        if (sourceUa == null && identity?.ua == null) {
            out.putAll(downloadChromeHeaders(mobile))
        } else {
            // 有 UA 但缺 Sec-Fetch-* 时补（这些不与 UA 冲突，是行为头）
            if (out.keys.none { it.equals("Sec-Fetch-Mode", ignoreCase = true) }) {
                out["Sec-Fetch-Site"] = "same-origin"
                out["Sec-Fetch-Mode"] = "cors"
                out["Sec-Fetch-Dest"] = "empty"
            }
        }
        return out
    }

    /** 直接给 OkHttp 请求加指纹头。 */
    fun applyTo(request: Request.Builder, base: Map<String, String>, mobile: Boolean = true) {
        val merged = applyTo(base, mobile)
        merged.forEach { (k, v) -> request.header(k, v) }
    }
}
