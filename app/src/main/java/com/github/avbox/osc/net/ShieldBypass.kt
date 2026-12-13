package com.github.avbox.osc.net

import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.github.avbox.osc.util.AppContextHolder
import com.github.avbox.osc.util.DiagLog
import okhttp3.Interceptor
import okhttp3.Response
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 通用过盾：解决"站长给站点加浏览器验证（JS challenge + 通行 cookie）后源失效"的问题。
 *
 * 原理：OkHttp 拦截器检测盾特征（403/503/412/429 + 特征串或空体）→ 离屏 WebView 加载同 URL，
 * challenge 在真浏览器环境自动执行通过 → 从 CookieManager 提取通行 cookie → 注入重试。
 * cookie 按域名缓存带 TTL，有效期内零开销；过期自动重新求解。
 *
 * 通用性：不写任何站点规则，对"JS challenge + cookie 通行"型盾（自研盾 / CF 5 秒盾 / EdgeOne
 * 验证页）全部生效。局限：识别 WebView 环境的重盾过不了；首次求解多几秒；仅 GET。
 */
object ShieldBypass {

    private const val TAG = "Shield"
    /** 重试标记：防止盾页也过不掉时无限求解。 */
    private const val BYPASS_HEADER = "X-Shield-Probe"
    /** cookie 默认有效期。 */
    private const val DEFAULT_TTL_MS = 30L * 60 * 1000
    /** 求解总超时（WebView 加载 + challenge 执行）。 */
    private const val SOLVE_TIMEOUT_MS = 18_000L

    private val cache = ConcurrentHashMap<String, CachedCookie>()
    private val solving = ConcurrentHashMap<String, Any>()

    private class CachedCookie(val cookie: String, val expireAt: Long)

    /** 盾特征串（小写匹配）。 */
    private val MARKERS = listOf(
        "browser verification", "cf-browser-verification", "cf_chl", "just a moment",
        "checking your browser", "ddos-guard", "安全验证", "浏览器验证", "人机验证", "verify", "captcha",
    )

    private val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 15; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    fun interceptor(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        if (!request.method.equals("GET", true) || request.header(BYPASS_HEADER) != null) {
            return@Interceptor chain.proceed(request)
        }
        val host = request.url.host
        val cached = validCookie(host)
        val effective = if (cached != null && request.header("Cookie") == null) {
            request.newBuilder().header("Cookie", cached).build()
        } else {
            request
        }

        var response = chain.proceed(effective)
        if (!hitsShield(response)) return@Interceptor response

        val bodyLen = runCatching { response.peekBody(64).string().length }.getOrDefault(-1)
        DiagLog.i(TAG, "shield hit host=$host code=${response.code} bodyLen=$bodyLen url=${request.url.encodedPath.take(60)}")

        val cookie = solve(host, request.url.toString())
        if (cookie.isNullOrBlank()) {
            DiagLog.i(TAG, "shield solve failed host=$host")
            return@Interceptor response
        }
        cache.put(host, CachedCookie(cookie, System.currentTimeMillis() + DEFAULT_TTL_MS))
        DiagLog.i(TAG, "shield pass host=$host cookieLen=${cookie.length}")
        val retry = effective.newBuilder()
            .header("Cookie", merge(effective.header("Cookie"), cookie))
            .header(BYPASS_HEADER, "1")
            .build()
        response.close()
        chain.proceed(retry)
    }

    /** 盾特征判定：4xx/5xx 限频码 + 特征串或空体。peekBody 不消耗原 body。 */
    private fun hitsShield(response: Response): Boolean {
        val code = response.code
        if (code != 403 && code != 503 && code != 412 && code != 429) return false
        val body = runCatching { response.peekBody(4096).string() }.getOrDefault("")
        if (body.isEmpty()) return true
        val s = body.lowercase()
        return MARKERS.any { s.contains(it) }
    }

    private fun validCookie(host: String): String? {
        val c = cache[host] ?: return null
        if (System.currentTimeMillis() > c.expireAt) {
            cache.remove(host)
            return null
        }
        return c.cookie
    }

    /** 合并 cookie：盾通行 cookie 同名覆盖原有。 */
    private fun merge(existing: String?, shield: String): String {
        if (existing.isNullOrBlank()) return shield
        val shieldParts = shield.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        val shieldNames = shieldParts.map { it.substringBefore('=').trim().lowercase() }.toSet()
        val kept = existing.split(';')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.substringBefore('=').trim().lowercase() !in shieldNames }
        return (kept + shieldParts).joinToString("; ")
    }

    /**
     * WebView 离屏求解（主线程创建 WebView，IO 线程 latch 等待）。
     * 判定通过：出现求解前没有的新 cookie（challenge 通过的标志）。
     * per-host 互斥：并发撞盾只解一次，其余复用结果。
     */
    private fun solve(host: String, url: String): String? {
        val mutex = solving.computeIfAbsent(host) { Any() }
        synchronized(mutex) {
            validCookie(host)?.let { return it }
            val result = AtomicReference<String?>(null)
            val latch = CountDownLatch(1)
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                var web: WebView? = null
                try {
                    val ctx = AppContextHolder.context() ?: throw IllegalStateException("no context")
                    val mgr = CookieManager.getInstance()
                    mgr.setAcceptCookie(true)
                    val before = mgr.getCookie(url) ?: ""
                    web = WebView(ctx)
                    web.layoutParams = android.view.ViewGroup.LayoutParams(1, 1)
                    val settings = web.settings
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.userAgentString = MOBILE_UA
                    settings.blockNetworkImage = false
                    mgr.setAcceptThirdPartyCookies(web, true)
                    web.webViewClient = object : WebViewClient() {
                        private var checked = 0
                        override fun onPageFinished(view: WebView, finishedUrl: String) {
                            fun check() {
                                if (latch.count == 0L) return
                                val now = mgr.getCookie(finishedUrl) ?: ""
                                if (addedCookie(before, now)) {
                                    result.compareAndSet(null, now)
                                    latch.countDown()
                                } else if (++checked < 3) {
                                    handler.postDelayed({ check() }, 1200)
                                } else {
                                    latch.countDown()
                                }
                            }
                            check()
                        }
                    }
                    web.loadUrl(url)
                } catch (t: Throwable) {
                    DiagLog.e(TAG, "shield solve error", t)
                    latch.countDown()
                }
                // 无论成败，求解结束统一销毁（post 在 post-loadUrl 之后注册，latch 等待后执行）
                handler.postDelayed({
                    runCatching {
                        web?.stopLoading()
                        web?.destroy()
                    }
                }, SOLVE_TIMEOUT_MS + 2000L)
            }
            latch.await(SOLVE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            return result.get()
        }
    }

    /** 出现了求解前没有的 cookie 名 = challenge 通过。 */
    private fun addedCookie(before: String, now: String): Boolean {
        if (now.isBlank()) return false
        val beforeNames = before.split(';')
            .map { it.trim().substringBefore('=').lowercase() }
            .toSet()
        return now.split(';').any {
            val n = it.trim().substringBefore('=').lowercase()
            n.isNotEmpty() && n !in beforeNames
        }
    }
}
