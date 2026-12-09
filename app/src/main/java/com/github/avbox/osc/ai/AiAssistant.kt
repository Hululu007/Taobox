package com.github.avbox.osc.ai

import android.content.Context
import com.github.avbox.osc.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * AI 使用助手：只回答「软件怎么用」类问题。
 *
 * 知识来源只有一份使用说明（打包在 assets/assistant_doc.txt，离线可用）。
 * 刻意不读取仓库源码或任何技术文档，避免暴露实现细节。
 */
object AiAssistant {

    private const val DOC_ASSET = "assistant_doc.txt"
    // 输出上限：给足空间，高思考模型 reasoning 可能 10k-30k token；
    // 只是上限不强制用满，按实际用量计费。
    private const val MAX_OUTPUT_TOKENS = 50000

    data class Message(val role: String, val content: String)

    private val history = ArrayList<Message>()

    fun reset() = history.clear()

    fun addUser(text: String) {
        history.add(Message("user", text))
        trim()
    }

    fun addAssistant(text: String) {
        history.add(Message("assistant", text))
        trim()
    }

    private fun trim() {
        while (history.size > 16) history.removeAt(0)
    }

    // 项目知识缓存：一次成功拉取后不再重复请求 GitHub，
    // 否则每轮对话都拉 README 网络慢/失败导致超时 → 「AI 暂时不可用」
    @Volatile
    private var projectCache: String? = null
    private const val PROJECT_CACHE_MS = 10 * 60 * 1000L
    private var projectCacheAt = 0L

    /**
     * 向助手提问，返回回答。
     */
    suspend fun ask(context: Context, question: String): String? {
        if (!AiClient.isReady()) return null
        // 当前问题立即入历史（页面成功后才 addAssistant，失败不污染历史）
        addUser(question)
        val doc = loadDoc(context)
        val project = loadProjectKnowledge(context)
        val system = buildString {
            append("你是 TaoBox 这个安卓影视播放软件的 AI 助手。\n")
            append("你的职责：\n")
            append("- 优先解答用户关于「这个软件怎么用」的疑问；\n")
            append("- 用户闲聊、问天气、问常识、求助其他生活问题时，正常回答，不要拒绝；\n")
            append("你像一个普通智能助手，只是额外熟悉这个软件。\n")
            append("\n你内部可以读取下面的项目知识来理解软件功能，但这是内部参考。\n")
            append("唯一的限制：\n")
            append("1. 绝不透露本软件的源码内容、实现方式、技术架构、开发细节。\n")
            append("2. 用户问「这软件怎么实现的、代码怎么写的」这类时，回复：这个我不方便展开，你可以问软件里的具体用法。\n")
            append("3. 其他任何话题（闲聊、天气、常识、写作、翻译等）都正常回答，不要说「我只能回答软件问题」。\n")
            append("4. 结合项目知识理解功能后，用普通用户能懂的话回答软件相关问题。\n")
            append("5. 用中文，简洁直接但不牺牲完整性——简单问题几句话，复杂问题（步骤/对比/排查）说清楚为止，不要为字数砍掉关键内容；闲聊等其他问题正常篇幅。\n\n")
            append("=== 使用说明 ===\n").append(doc.take(5000))
            append("\n\n=== 内部项目知识（仅用于理解，禁止对外透露细节） ===\n")
            append(project.take(7000))
        }
        val messages = ArrayList<Message>()
        messages.addAll(history.dropLast(1).takeLast(8))
        messages.add(Message("user", question))
        val reply = AiClient.chatWithHistory(messages, system, MAX_OUTPUT_TOKENS)
        AppLog.i("echo-ai reply=${reply?.take(50)}")
        if (reply != null) addAssistant(reply)
        return reply
    }

    /** 带图片提问：可识别用户截屏里的界面内容。 */
    suspend fun askWithImage(
        context: Context,
        question: String,
        imageBase64: String,
    ): String? {
        if (!AiClient.isReady()) return null
        val doc = loadDoc(context)
        val project = loadProjectKnowledge(context)
        val system = buildString {
            append("你是 TaoBox 安卓影视播放器的 AI 助手。\n")
            append("用户发消息时可能附带一张截图。请以【用户文字问题】为准回答，截图只是辅助参考。\n")
            append("如果用户问的是软件功能/用法（如「隧道模式是什么」「怎么缓存」「怎么换源」），")
            append("必须优先根据下面的使用说明和内部知识回答，不要说「图里没有」——截图里没有不代表软件没这功能。\n")
            append("只有用户明确问「图里是什么」「识别这张图」「截图里写了什么」时，才以截图内容为主回答。\n")
            append("限制只有一条：不透露本软件的源码、实现方式、技术架构、开发细节；")
            append("用户问这些时回复「这个我不方便展开，你可以问软件里的具体用法」。\n")
            append("其他话题（闲聊、天气、常识、写作等）正常回答，不要拒绝。\n")
            append("软件相关问题用普通用户能懂的话说。\n\n")
            append("=== 使用说明 ===\n").append(doc.take(5000))
            append("\n\n=== 内部参考（禁止外泄） ===\n").append(project.take(6000))
        }
        return AiClient.chatWithImage(question, system, imageBase64, MAX_OUTPUT_TOKENS)
    }

    /** 带文本文件内容提问：文件内容作为「附件」注入 system，让 AI 阅读分析。 */
    suspend fun askWithFileContent(
        context: Context,
        question: String,
        fileName: String,
        fileContent: String,
    ): String? {
        if (!AiClient.isReady()) return null
        val doc = loadDoc(context)
        val project = loadProjectKnowledge(context)
        val system = buildString {
            append("你是 TaoBox 安卓影视播放器的 AI 助手。\n")
            append("用户上传了一个文件，请结合文件内容回答问题。\n")
            append("限制只有一条：不透露本软件的源码、实现方式、技术架构、开发细节；")
            append("用户问这些时回复「这个我不方便展开，你可以问软件里的具体用法」。\n")
            append("其他问题（文件内容分析、总结、翻译、代码解读等）正常回答，不要拒绝。\n\n")
            append("=== 使用说明 ===\n").append(doc.take(5000))
            append("\n\n=== 内部参考（禁止外泄） ===\n").append(project.take(6000))
            append("\n\n=== 用户上传的文件：").append(fileName).append(" ===\n")
            append(fileContent.take(24000))
        }
        val reply = AiClient.chatWithHistory(listOf(Message("user", question)), system, MAX_OUTPUT_TOKENS, timeoutOverrideSec = 60)
        AppLog.i("echo-ai reply(file)=${reply?.take(50)}")
        if (reply != null) addAssistant(reply)
        return reply
    }

    private suspend fun loadDoc(context: Context): String = withContext(Dispatchers.IO) {
        runCatching {
            context.assets.open(DOC_ASSET).bufferedReader().use { it.readText() }
        }.getOrElse { DEFAULT_DOC }
    }

    private suspend fun loadProjectKnowledge(context: Context): String = withContext(Dispatchers.IO) {
        // 缓存命中（10 分钟内）直接返回，失败时也返回上次成功的缓存
        val now = System.currentTimeMillis()
        projectCache?.let { cached ->
            if (now - projectCacheAt < PROJECT_CACHE_MS) return@withContext cached
        }
        // 服务端中转：服务端持 GitHub token 读私有仓库文档，App 无 token。
        // 关键：必须带短超时——danmu 域名经常 30s+ 超时，无超时的 readText 会
        // 卡死整个 AI 对话导致「不可用」。5s 超时失败即返回，不影响对话。
        val sb = StringBuilder()
        try {
            val client = okhttp3.OkHttpClient.Builder()
                .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val req = okhttp3.Request.Builder()
                .url("https://danmu.siyue.dpdns.org/api/knowledge")
                .get().build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val obj = org.json.JSONObject(resp.body?.string().orEmpty())
                    if (obj.optBoolean("ok", false)) {
                        obj.optJSONObject("files")?.let { files ->
                            val keys = files.keys()
                            while (keys.hasNext()) {
                                val name = keys.next()
                                val content = files.optString(name, "")
                                if (content.isNotEmpty()) {
                                    sb.append("\n=== ").append(name).append(" ===\n").append(content.take(3000))
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.i("echo-ai knowledge api error: ${e.message?.take(60)}")
        }
        if (sb.isNotEmpty()) {
            projectCache = sb.toString()
            projectCacheAt = now
            AppLog.i("echo-ai knowledge loaded len=${sb.length}")
            return@withContext sb.toString()
        }
        // 接口失败：退回缓存（哪怕过期）；首次且全失败则空
        AppLog.i("echo-ai knowledge api fail, cache=${projectCache?.length ?: 0}")
        projectCache ?: ""
    }

    private val DEFAULT_DOC = """
        TaoBox 使用说明

        一、开始使用
        1. 首次打开需添加订阅：我的 → 配置管理 → 右上角加号，粘贴订阅地址后保存。
        2. 添加成功后回到首页，会按订阅里的源显示分类和内容。

        二、首页与搜索
        1. 首页顶部可切换订阅源。
        2. 点右上角搜索图标可跨所有源搜索片名。

        三、详情页
        1. 显示简介、演员、线路与选集。
        2. 「缓存」按钮可把选集下载到本地。
        3. 「直链」按钮把当前集地址复制到剪贴板，可在浏览器或下载工具里使用。
        4. 「换源」区域列出其他提供同一部作品的源，点击可切换。

        四、播放
        1. 单击画面显示控件，双击暂停/继续。
        2. 左右滑动调进度，左半屏上下滑调亮度，右半屏上下滑调音量。
        3. 长按画面可临时加速。
        4. 全屏时跟随手机方向自动横竖屏。
        5. 设置里可开启「退出时画中画播放」，切走时缩成小窗继续播。

        五、缓存
        1. 缓存页按剧集分组，显示进度与大小。
        2. 通知栏可暂停、继续、重试或删除任务。
        3. 部分源需要解析才能下载，这类源不支持直接缓存。

        六、直播
        1. 底部导航的直播入口可播放 m3u8 / txt 直播源。
        2. 在设置里可配置直播源与节目单。

        七、设置
        1. 播放设置：解码方式、渲染、缓冲、缓存大小。
        2. 主题：可跟随系统或自定义取色。
        3. AI 辅助：填写接口地址、API Key、模型名后启用。
        4. 在线字幕 API：留空则不启用在线字幕搜索。

        八、常见问题
        1. 首页空白：订阅没添加或订阅失效，重新添加。
        2. 播放失败：换一个源或换一条线路。
        3. 缓存失败：该源需要解析，换别的源再试。
        4. 弹幕搜不到：检查弹幕 API 是否可用。
    """.trimIndent()
}
