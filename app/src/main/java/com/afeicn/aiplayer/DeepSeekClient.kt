package com.afeicn.aiplayer

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * DeepSeek 兜底解析的网络 + 编排层。
 *
 * [LlmTransport] 抽象「一次对话补全」：给 system+user，返回助手文本内容。真实实现
 * [HttpLlmTransport] 走 OpenAI 兼容接口（`/chat/completions`，Bearer 鉴权，强制 JSON 输出），
 * 端点由设置页配置（默认 DeepSeek，也可填 qwen 等兼容服务）；单测注入假 transport 返回固定文本，不联网。
 *
 * [DeepSeekClient] 只做编排：组 prompt → transport → [DeepSeekResponseParser] 校验。
 */

/** 一次对话补全抽象：返回助手回复的文本内容（失败抛异常）。 */
fun interface LlmTransport {
    fun complete(systemPrompt: String, userPrompt: String, model: String, apiKey: String): String
}

/**
 * 标题清洗的一条结果。[raw] 是送出去的那条原标题（用它对回具体的下载记录），
 * [season]、[episode] 为 0 表示模型也认不出，调用方退回规则解析。
 */
data class TidyHint(val raw: String, val series: String, val season: Int, val episode: Int)

class DeepSeekClient(
    private val transport: LlmTransport,
    private val apiKey: String,
    private val model: String
) {
    /** 搜索结果页 → 校验后的影片链接；Key 空或异常返回空。 */
    fun extractResults(keyword: String, html: String, base: String): List<ExtractedResult> {
        if (apiKey.isBlank()) return emptyList()
        val raw = runCatching {
            transport.complete(DeepSeekPrompt.searchSystem(), DeepSeekPrompt.searchUser(keyword, html), model, apiKey)
        }.getOrNull() ?: return emptyList()
        return DeepSeekResponseParser.parseResults(raw, base)
    }

    /** 详情页 → 校验后的剧集链接；Key 空或异常返回空。 */
    fun extractEpisodes(title: String, html: String, base: String): List<ExtractedEpisode> {
        if (apiKey.isBlank()) return emptyList()
        val raw = runCatching {
            transport.complete(DeepSeekPrompt.episodeSystem(), DeepSeekPrompt.episodeUser(title, html), model, apiKey)
        }.getOrNull() ?: return emptyList()
        return DeepSeekResponseParser.parseEpisodes(raw, base)
    }

    /**
     * 用户粘的页面 HTML（首页/列表/详情/播放页皆可）→ 候选搜索规则（带 `{kw}` 模板、同域）。
     *
     * 返回的只是**候选**：调用方必须逐条实测后才能认定源可用，别把「模型给了模板」当成「源可用」。
     */
    fun suggestSearchRules(pageUrl: String, html: String, siteBase: String): List<SearchRule> {
        if (apiKey.isBlank() || html.isBlank()) return emptyList()
        val raw = runCatching {
            transport.complete(DeepSeekPrompt.searchRuleSystem(), DeepSeekPrompt.searchRuleUser(pageUrl, html), model, apiKey)
        }.getOrNull() ?: return emptyList()
        return DeepSeekResponseParser.parseSearchRules(raw, siteBase)
    }

    /** 站点页面 → 简短站名（展示用）；Key 空、页面空或模型认不出返回 null，调用方自行退回标题/域名。 */
    fun suggestSiteName(pageUrl: String, html: String): String? {
        if (apiKey.isBlank() || html.isBlank()) return null
        val raw = runCatching {
            transport.complete(DeepSeekPrompt.siteNameSystem(), DeepSeekPrompt.siteNameUser(pageUrl, html), model, apiKey)
        }.getOrNull() ?: return null
        return DeepSeekResponseParser.parseSiteName(raw)
    }

    /**
     * 一批「垃圾标题」→ 片名/季/集。整批一次问完（[titles] 全送），调用方据此做到同一批只调一次。
     *
     * 只在规则剥不干净时调用：常规标题用规则就能出片名，没必要花 token。
     * Key 空、标题空、请求失败都返回空列表，绝不抛异常。
     */
    fun extractTidyHints(titles: List<String>): List<TidyHint> {
        if (apiKey.isBlank() || titles.isEmpty()) return emptyList()
        val raw = runCatching {
            transport.complete(DeepSeekPrompt.tidySystem(), DeepSeekPrompt.tidyUser(titles), model, apiKey)
        }.getOrNull() ?: return emptyList()
        return DeepSeekResponseParser.parseTidyHints(raw)
    }
}

/** DeepSeek OpenAI 兼容接口真实实现：POST JSON + Bearer，返回 choices[0].message.content。 */
class HttpLlmTransport(
    private val endpoint: String = "https://api.deepseek.com/chat/completions",
    private val timeoutMs: Int = 20_000
) : LlmTransport {
    override fun complete(systemPrompt: String, userPrompt: String, model: String, apiKey: String): String {
        val body = JSONObject().apply {
            put("model", model)
            put("temperature", 0)
            put("max_tokens", 2000)
            put("response_format", JSONObject().put("type", "json_object"))
            put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", systemPrompt))
                .put(JSONObject().put("role", "user").put("content", userPrompt)))
        }.toString()

        val connection = (URL(endpoint).openConnection() as HttpURLConnection)
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Authorization", "Bearer $apiKey")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
            check(code in 200..299) { "补全接口 HTTP $code" }
            return JSONObject(text)
                .optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("message")?.optString("content").orEmpty()
        } finally {
            connection.disconnect()
        }
    }
}

/**
 * 「测试连接」的结果。[message] 是给设置页直接显示的一句话，不再往外抛异常。
 */
data class LlmConnectionResult(val ok: Boolean, val httpCode: Int?, val message: String)

/**
 * 连通性测试：往补全接口发一条最短对话，只验「接口地址 + Key + 模型名」三件事。
 *
 * 故意不带正式解析用的 `response_format: json_object`——DeepSeek 认这个字段，不少
 * OpenAI 兼容网关（含部分 qwen 接入点）会因此直接 400，拿它测会把能用的地址判死。
 */
class LlmConnectionTest(private val timeoutMs: Int = 15_000) {

    fun run(endpoint: String, model: String, apiKey: String): LlmConnectionResult {
        if (apiKey.isBlank()) return LlmConnectionResult(false, null, "没填 API Key")
        if (model.isBlank()) return LlmConnectionResult(false, null, "没填模型名")
        val body = JSONObject().apply {
            put("model", model)
            put("max_tokens", 32)
            put("messages", JSONArray()
                .put(JSONObject().put("role", "user").put("content", "只回复两个字：通了")))
        }.toString()
        return try {
            val connection = (URL(endpoint).openConnection() as HttpURLConnection)
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = timeoutMs
                connection.readTimeout = timeoutMs
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("Authorization", "Bearer $apiKey")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                interpret(code, stream?.readBytes()?.toString(Charsets.UTF_8).orEmpty())
            } finally {
                connection.disconnect()
            }
        } catch (e: IOException) {
            LlmConnectionResult(false, null, "连不上这个地址：${e.message ?: e.javaClass.simpleName}")
        } catch (e: Exception) {
            LlmConnectionResult(false, null, "测试失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    companion object {
        /** HTTP 码 + 响应体 → 给用户看的一句话。纯函数，单测直接覆盖各分支。 */
        fun interpret(httpCode: Int, body: String): LlmConnectionResult {
            val serverError = runCatching {
                JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
            }.getOrNull().orEmpty().trim()

            if (httpCode in 200..299) {
                val content = runCatching {
                    JSONObject(body).optJSONArray("choices")?.optJSONObject(0)
                        ?.optJSONObject("message")?.optString("content").orEmpty()
                }.getOrNull().orEmpty().replace('\n', ' ').trim()
                return if (content.isNotBlank()) {
                    LlmConnectionResult(true, httpCode, "连接成功，模型回了「${content.take(40)}」")
                } else {
                    LlmConnectionResult(false, httpCode,
                        "接口通了但没回内容：模型名可能不对，或它把 token 都花在思考上（换非思考模型试试）")
                }
            }

            val hint = when {
                httpCode == 401 || httpCode == 403 -> "鉴权失败：Key 不对，或这个 Key 没有该模型的权限"
                httpCode == 404 -> "接口路径不存在（404）：检查基址是不是少了 /v1"
                httpCode == 400 -> "接口拒绝了这个请求"
                httpCode in 500..599 -> "服务端出错"
                else -> "HTTP $httpCode"
            }
            return LlmConnectionResult(false, httpCode,
                if (serverError.isNotBlank()) "$hint（$serverError）" else hint)
        }
    }
}
