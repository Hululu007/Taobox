package com.github.avbox.osc.download.kernel

import com.github.avbox.osc.util.KV
import com.github.avbox.osc.util.KVKeys

/**
 * Ghost-Downloader-3 内核移植：身份预设（Identity Presets）。
 *
 * 移植自 Ghost app/client.py 的 matchIdentityPreset()：
 * 按 host 匹配规则，不同站点用不同的 UA / 附加请求头，
 * 规避 CDN 对 UA 的风控（有的站必须带 Referer，有的必须带移动端 UA）。
 *
 * 规则格式（KV 里存 JSON 数组）：
 * [
 *   {"enabled":true,"hosts":["*.xgplay17.com","svip.xgplay17.com"],
 *    "ua":"Mozilla/5.0 ...","headers":{"Referer":"https://svip.xgplay17.com/"}}
 * ]
 */
object GhostIdentity {

    private const val KEY = "ghost_identity_presets"

    data class Preset(
        val enabled: Boolean,
        val hosts: List<String>,
        val ua: String?,
        val headers: Map<String, String>,
    ) {
        fun matches(host: String): Boolean {
            if (!enabled) return false
            val h = host.lowercase()
            return hosts.any { raw ->
                val p = raw.trim().lowercase()
                if (p.startsWith("*.")) {
                    val suffix = p.substring(2)
                    h == suffix || h.endsWith("." + suffix)
                } else {
                    h == p
                }
            }
        }
    }

    /** 读取全部预设。 */
    fun presets(): List<Preset> {
        val raw = KV.get<String>(KEY, "") ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val hosts = buildList {
                        val ha = o.optJSONArray("hosts")
                        for (j in 0 until (ha?.length() ?: 0)) {
                            ha?.optString(j)?.takeIf { it.isNotBlank() }?.let { add(it) }
                        }
                    }
                    if (hosts.isEmpty()) continue
                    val headers = mutableMapOf<String, String>()
                    o.optJSONObject("headers")?.let { ho ->
                        ho.keys().forEach { k -> headers[k] = ho.optString(k, "") }
                    }
                    add(
                        Preset(
                            enabled = o.optBoolean("enabled", true),
                            hosts = hosts,
                            ua = o.optString("ua")?.takeIf { it.isNotBlank() },
                            headers = headers,
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    /** 保存预设列表。 */
    fun save(list: List<Preset>) {
        val arr = org.json.JSONArray()
        list.forEach { p ->
            arr.put(
                org.json.JSONObject().apply {
                    put("enabled", p.enabled)
                    put("hosts", org.json.JSONArray(p.hosts))
                    p.ua?.let { put("ua", it) }
                    if (p.headers.isNotEmpty()) {
                        put("headers", org.json.JSONObject(p.headers))
                    }
                },
            )
        }
        KV.put(KEY, arr.toString())
    }

    /** 按 host 找出命中的预设（取第一个）。 */
    fun presetFor(host: String?): Preset? {
        if (host.isNullOrBlank()) return null
        return presets().firstOrNull { it.matches(host) }
    }

    /**
     * 给下载请求应用身份预设：
     * 返回最终要发的 UA 与附加请求头。
     */
    fun apply(baseHeaders: Map<String, String>, host: String?): Pair<String?, Map<String, String>> {
        val p = presetFor(host) ?: return (null to baseHeaders)
        val merged = baseHeaders.toMutableMap()
        p.headers.forEach { (k, v) -> merged[k] = v }
        return (p.ua to merged)
    }

    /** 常用预设模板：移动端 UA + Referer（多数国内视频站需要）。 */
    fun defaultPresets(): List<Preset> = listOf(
        Preset(
            enabled = true,
            hosts = listOf("*.xgplay17.com", "*.xgplay13.com", "*.dibgrt.com"),
            ua = "Mozilla/5.0 (Linux; Android 15; ASUS_AI2205_A) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
            headers = mapOf(
                "Referer" to "https://svip.xgplay17.com/",
                "Origin" to "https://svip.xgplay17.com",
            ),
        ),
    )
}
