package com.github.avbox.osc.net

import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.github.avbox.osc.util.AppContextHolder
import com.github.avbox.osc.util.DiagLog
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * py 源（Chaquopy requests/socket 层）过盾的 Java 桥：python 侧 shield.py 检测到盾特征后
 * 调 [solve]，这里用离屏 WebView 加载同 URL 让 challenge 自动执行，返回通行 cookie。
 * 与 ShieldBypass（OkHttp 拦截器）共用 cookie 缓存语义，独立求解入口。
 */
object ShieldBridge {

    private const val TAG = "Shield"
    private const val SOLVE_TIMEOUT_MS = 18_000L
    private val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 15; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val cache = ConcurrentHashMap<String, CachedCookie>()
    private val solving = ConcurrentHashMap<String, Any>()

    private class CachedCookie(val cookie: String, val expireAt: Long)

    /** 最近 10 分钟内解过但失败的 host 暂缓重试（避免每次请求都等 18s 超时）。 */
    private val failedUntil = ConcurrentHashMap<String, Long>()

    private fun cached(host: String): String? {
        val c = cache[host] ?: return null
        if (System.currentTimeMillis() > c.expireAt) {
            cache.remove(host)
            return null
        }
        return c.cookie
    }

    /** py 侧诊断日志入口（shield.py 观测用，Chaquopy 桥）。 */
    @JvmStatic
    fun diag(msg: String) {
        DiagLog.i(TAG, msg)
    }

    /**
     * 求解指定 URL 的通行 cookie（Chaquopy 静态方法，py 直接调）。
     * 成功返回 cookie 串；失败返回 null（py 侧原样返回响应）。
     */
    @JvmStatic
    fun solve(url: String): String? {
        val host = runCatching { java.net.URL(url).host }.getOrNull() ?: return null
        cached(host)?.let { return it }
        failedUntil[host]?.let { if (System.currentTimeMillis() < it) return null }

        val mutex = solving.computeIfAbsent(host) { Any() }
        synchronized(mutex) {
            cached(host)?.let { return it }
            DiagLog.i(TAG, "bridge solve start host=$host url=${url.take(60)}")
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
                    mgr.setAcceptThirdPartyCookies(web, true)
                    web.webViewClient = object : WebViewClient() {
                        private var checks = 0
                        override fun onPageFinished(view: WebView, finishedUrl: String) {
                            fun check() {
                                if (latch.count == 0L) return
                                val now = mgr.getCookie(finishedUrl) ?: ""
                                val added = now.split(';').any {
                                    val n = it.trim().substringBefore('=').lowercase()
                                    n.isNotEmpty() && n !in before.split(';')
                                        .map { b -> b.trim().substringBefore('=').lowercase() }
                                }
                                if (added) {
                                    result.compareAndSet(null, now)
                                    latch.countDown()
                                } else if (++checks < 4) {
                                    handler.postDelayed({ check() }, 1500)
                                } else {
                                    latch.countDown()
                                }
                            }
                            check()
                        }
                    }
                    web.loadUrl(url)
                } catch (t: Throwable) {
                    DiagLog.e(TAG, "bridge solve error", t)
                    latch.countDown()
                }
                handler.postDelayed({
                    runCatching {
                        web?.stopLoading()
                        web?.destroy()
                    }
                }, SOLVE_TIMEOUT_MS + 2000L)
            }
            latch.await(SOLVE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val cookie = result.get()
            if (cookie.isNullOrBlank()) {
                failedUntil[host] = System.currentTimeMillis() + 10 * 60 * 1000
                DiagLog.i(TAG, "bridge solve failed host=$host (cooldown 10min)")
                return null
            }
            cache[host] = CachedCookie(cookie, System.currentTimeMillis() + 30L * 60 * 1000)
            DiagLog.i(TAG, "bridge solve ok host=$host cookieLen=${cookie.length}")
            return cookie
        }
    }
}
