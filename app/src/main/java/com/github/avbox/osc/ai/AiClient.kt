package com.github.avbox.osc.ai

import com.github.avbox.osc.util.AppLog
import com.github.avbox.osc.util.KV
import com.github.avbox.osc.util.KVKeys
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * AI 能力接入：OpenAI 兼容协议（/chat/completions），
 * 支持 OpenAI、DeepSeek、通义、硅基流动、本地 Ollama 等任意兼容服务。
 */
object AiClient {

    data class Config(
        val enabled: Boolean,
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val timeoutSec: Int,
    )

    fun config(): Config = Config(
        enabled = KV.get(KVKeys.AI_ENABLED, false),
        baseUrl = KV.get(KVKeys.AI_BASE_URL, DEFAULT_BASE).trim(),
        apiKey = KV.get(KVKeys.AI_API_KEY, "").trim(),
        model = KV.get(KVKeys.AI_MODEL, DEFAULT_MODEL).trim(),
        timeoutSec = KV.get(KVKeys.AI_TIMEOUT_SEC, 20).coerceIn(5, 120),
    )

    fun isReady(): Boolean {
        val c = config()
        return c.enabled && c.baseUrl.isNotEmpty() && c.model.isNotEmpty()
    }

    private fun client(timeoutSec: Int): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
        .readTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
        .writeTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
        .build()

    private fun endpoint(base: String): String {
        val b = base.trimEnd('/')
        return when {
            b.endsWith("/chat/completions") -> b
            b.endsWith("/v1") -> "$b/chat/completions"
            else -> "$b/v1/chat/completions"
        }
    }

    /** 单轮对话，返回纯文本；失败返回 null。 */
    suspend fun chat(prompt: String, system: String? = null, maxTokens: Int = 800): String? {
        val c = config()
        if (!c.enabled) return null
        if (c.baseUrl.isEmpty() || c.model.isEmpty()) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                val messages = JSONArray()
                if (!system.isNullOrBlank()) {
                    messages.put(JSONObject().apply {
                        put("role", "system")
                        put("content", system)
                    })
                }
                messages.put(JSONObject().apply {
                    put("role", "user")
                    put("content", prompt)
                })
                val body = JSONObject().apply {
                    put("model", c.model)
                    put("messages", messages)
                    put("temperature", 0.3)
                    put("max_tokens", maxTokens)
                    put("stream", false)
                }
                val req = Request.Builder()
                    .url(endpoint(c.baseUrl))
                    .apply { if (c.apiKey.isNotEmpty()) header("Authorization", "Bearer ${c.apiKey}") }
                    .header("Content-Type", "application/json")
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                client(c.timeoutSec).newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        AppLog.e("AiClient", "http ${resp.code}: ${text.take(200)}", null)
                        return@runCatching null
                    }
                    val obj = JSONObject(text)
                    val msg = obj.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                    val answer = msg?.optString("content")?.trim()
                    if (!answer.isNullOrBlank()) answer
                    else msg?.optString("reasoning_content")?.trim()?.takeIf { it.isNotBlank() }
                        ?: msg?.optString("reasoning")?.trim()
                }
            }.onFailure { AppLog.i("echo-ai err: ${it.message?.take(80)}") }.getOrNull()
        }
    }

    /** 只取 content 正文（不做 reasoning 兜底）：用于简介看点等"必须是成品文案"的场景，
     *  防止思考模型的 "Thinking Process:" 思考链被当成展示内容。 */
    suspend fun chatContentOnly(prompt: String, system: String? = null, maxTokens: Int = 4000): String? {
        val c = config()
        if (!c.enabled) return null
        if (c.baseUrl.isEmpty() || c.model.isEmpty()) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                val messages = JSONArray()
                if (!system.isNullOrBlank()) {
                    messages.put(JSONObject().apply {
                        put("role", "system")
                        put("content", system)
                    })
                }
                messages.put(JSONObject().apply {
                    put("role", "user")
                    put("content", prompt)
                })
                val body = JSONObject().apply {
                    put("model", c.model)
                    put("messages", messages)
                    put("temperature", 0.3)
                    put("max_tokens", maxTokens)
                    put("stream", false)
                }
                val req = Request.Builder()
                    .url(endpoint(c.baseUrl))
                    .apply { if (c.apiKey.isNotEmpty()) header("Authorization", "Bearer ${c.apiKey}") }
                    .header("Content-Type", "application/json")
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                client(c.timeoutSec).newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        AppLog.e("AiClient", "http ${resp.code}: ${text.take(200)}", null)
                        return@runCatching null
                    }
                    val obj = JSONObject(text)
                    val msg = obj.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                    msg?.optString("content")?.trim()?.takeIf { it.isNotBlank() }
                }
            }.onFailure { AppLog.i("echo-ai err: ${it.message?.take(80)}") }.getOrNull()
        }
    }

    /** 多轮对话：messages 为 (role, content) 序列。 */
    suspend fun chatWithHistory(
        messages: List<com.github.avbox.osc.ai.AiAssistant.Message>,
        system: String? = null,
        maxTokens: Int = 800,
        timeoutOverrideSec: Int = 0,
    ): String? {
        val c = config()
        if (!c.enabled || c.baseUrl.isEmpty() || c.model.isEmpty()) return null
        val useTimeout = if (timeoutOverrideSec > 0) timeoutOverrideSec.coerceAtLeast(c.timeoutSec) else c.timeoutSec
        return withContext(Dispatchers.IO) {
            runCatching {
                val arr = JSONArray()
                if (!system.isNullOrBlank()) {
                    arr.put(JSONObject().apply {
                        put("role", "system")
                        put("content", system)
                    })
                }
                messages.forEach { m ->
                    arr.put(JSONObject().apply {
                        put("role", m.role)
                        put("content", m.content)
                    })
                }
                val body = JSONObject().apply {
                    put("model", c.model)
                    put("messages", arr)
                    put("temperature", 0.4)
                    put("max_tokens", maxTokens)
                    put("stream", false)
                }
                val req = Request.Builder()
                    .url(endpoint(c.baseUrl))
                    .apply { if (c.apiKey.isNotEmpty()) header("Authorization", "Bearer ${c.apiKey}") }
                    .header("Content-Type", "application/json")
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                client(useTimeout).newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        AppLog.i("echo-ai http ${resp.code}: ${text.take(200)}")
                        return@runCatching null
                    }
                    val msg = JSONObject(text).optJSONArray("choices")
                        ?.optJSONObject(0)
                        ?.optJSONObject("message")
                    val answer = msg?.optString("content")?.trim()
                    if (!answer.isNullOrBlank()) answer
                    else msg?.optString("reasoning_content")?.trim()?.takeIf { it.isNotBlank() }
                        ?: msg?.optString("reasoning")?.trim()
                }
            }.onFailure { AppLog.i("echo-ai err: ${it.message?.take(80)}") }.getOrNull()
        }
    }

    /** 要求模型只回一个 JSON 数组，返回解析后的字符串列表。 */
    suspend fun chatList(prompt: String, system: String? = null, maxTokens: Int = 600): List<String> {
        val raw = chat(prompt, system, maxTokens) ?: return emptyList()
        return parseStringList(raw)
    }

    fun parseStringList(raw: String): List<String> {
        val text = raw.trim()
        // 去掉 ```json 围栏
        val cleaned = text
            .removePrefix("```json").removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('[')
        val end = cleaned.lastIndexOf(']')
        if (start < 0 || end <= start) return emptyList()
        return runCatching {
            val arr = JSONArray(cleaned.substring(start, end + 1))
            (0 until arr.length()).mapNotNull { i ->
                arr.opt(i)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            }
        }.getOrDefault(emptyList())
    }

    /** 思考等级 0=快 1=标准 2=深度，映射到 reasoning_effort / temperature。 */
    fun thinkingLevel(): Int = KV.get(KVKeys.AI_THINKING_LEVEL, 1).coerceIn(0, 3)

    /** 多模态对话：text 为文字，imageBase64 可选（data URI 或纯 base64）。 */
    suspend fun chatWithImage(
        prompt: String,
        system: String? = null,
        imageBase64: String? = null,
        maxTokens: Int = 900,
    ): String? {
        val c = config()
        if (!c.enabled || c.baseUrl.isEmpty() || c.model.isEmpty()) return null
        // 图片识别比纯文字慢得多（实测整屏截图 30s+），单独放宽超时到 60s
        val imageTimeout = c.timeoutSec.coerceAtLeast(60)
        return withContext(Dispatchers.IO) {
            runCatching {
                val messages = JSONArray()
                if (!system.isNullOrBlank()) {
                    messages.put(JSONObject().apply {
                        put("role", "system"); put("content", system)
                    })
                }
                val userContent = JSONObject()
                userContent.put("type", "text")
                userContent.put("text", prompt)
                val contentArr = JSONArray()
                contentArr.put(userContent)
                if (!imageBase64.isNullOrBlank()) {
                    val uri = if (imageBase64.startsWith("data:")) imageBase64
                        else "data:image/jpeg;base64,$imageBase64"
                    contentArr.put(JSONObject().apply {
                        put("type", "image_url")
                        put("image_url", JSONObject().apply {
                            put("url", uri)
                            put("detail", "auto")
                        })
                    })
                }
                messages.put(JSONObject().apply {
                    put("role", "user")
                    put("content", contentArr)
                })
                val body = JSONObject().apply {
                    put("model", c.model)
                    put("messages", messages)
                    put("temperature", when (thinkingLevel()) {
                        0 -> 0.05; 1 -> 0.3; 2 -> 0.5; else -> 0.7
                    })
                    put("max_tokens", maxTokens)
                    put("stream", false)
                    put("reasoning_effort", when (thinkingLevel()) {
                        0 -> "none"
                        1 -> "low"
                        2 -> "medium"
                        else -> "high"
                    })
                }
                val req = Request.Builder()
                    .url(endpoint(c.baseUrl))
                    .apply { if (c.apiKey.isNotEmpty()) header("Authorization", "Bearer ${c.apiKey}") }
                    .header("Content-Type", "application/json")
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                client(imageTimeout).newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        AppLog.i("echo-ai http ${resp.code}: ${text.take(200)}")
                        return@runCatching null
                    }
                    val root = JSONObject(text)
                    val choices = root.optJSONArray("choices")
                    val answer = choices?.optJSONObject(0)?.optJSONObject("message")?.optString("content")?.trim()
                    // 部分模型（如 sensenova）把正文放在 reasoning / reasoning_content，content 可能为空
                    if (!answer.isNullOrBlank()) return@use answer
                    val msg = choices?.optJSONObject(0)?.optJSONObject("message")
                    msg?.optString("reasoning_content")?.trim()
                        ?.takeIf { it.isNotBlank() }
                        ?: msg?.optString("reasoning")?.trim()
                }
            }.onFailure { AppLog.i("echo-ai err: ${it.message?.take(80)}") }.getOrNull()
        }
    }

    const val DEFAULT_BASE = "https://api.deepseek.com"
    const val DEFAULT_MODEL = "deepseek-chat"
}
