package com.afeicn.aiplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自定义接口地址与「测试连接」的纯逻辑单测。
 *
 * 覆盖两块容易踩坑的地方：
 * - 各家 OpenAI 兼容服务给的地址写法不一（完整接口地址 / 只给 `/v1` 基址 / 少协议头）；
 * - 测试请求的失败分支要能告诉用户「下一步改什么」，而不是只报一个 HTTP 码。
 */
class AiEndpointTest {

    // ==================== 地址规范化 ====================

    @Test
    fun fullChatCompletionsUrlIsKeptAsIs() {
        assertEquals(
            "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
            AiSettingsStore.normalizeEndpoint("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions")
        )
    }

    @Test
    fun bareApiBaseGetsChatCompletionsAppended() {
        // 用户常粘的是基址（各家文档都这么写），补全路径由 App 补。
        assertEquals(
            "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
            AiSettingsStore.normalizeEndpoint("https://dashscope.aliyuncs.com/compatible-mode/v1/")
        )
        assertEquals(
            "https://api.deepseek.com/chat/completions",
            AiSettingsStore.normalizeEndpoint("https://api.deepseek.com")
        )
    }

    @Test
    fun missingSchemeIsFilledWithHttps() {
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            AiSettingsStore.normalizeEndpoint("api.openai.com/v1")
        )
    }

    @Test
    fun blankFallsBackToDefaultEndpoint() {
        assertEquals(AiSettingsStore.DEFAULT_BASE_URL, AiSettingsStore.normalizeEndpoint("   "))
    }

    // ==================== 测试结果解读 ====================

    @Test
    fun successShowsWhatTheModelReplied() {
        val body = """
            {"choices":[{"message":{"role":"assistant","content":"通了"}}]}
        """.trimIndent()
        val result = LlmConnectionTest.interpret(200, body)
        assertTrue(result.ok)
        assertEquals(200, result.httpCode)
        assertTrue(result.message, result.message.contains("通了"))
    }

    @Test
    fun http200WithEmptyContentIsReportedAsFailure() {
        // 思考模型把 max_tokens 吃光时会 200 但 content 为空——不能当成连通成功。
        val body = """{"choices":[{"message":{"role":"assistant","content":""}}]}"""
        val result = LlmConnectionTest.interpret(200, body)
        assertFalse(result.ok)
        assertTrue(result.message, result.message.contains("没回内容"))
    }

    @Test
    fun authFailurePointsAtTheKey() {
        val body = """{"error":{"message":"Invalid Authentication"}}"""
        val result = LlmConnectionTest.interpret(401, body)
        assertFalse(result.ok)
        assertTrue(result.message, result.message.contains("Key"))
        assertTrue(result.message, result.message.contains("Invalid Authentication"))
    }

    @Test
    fun notFoundPointsAtTheEndpointPath() {
        val result = LlmConnectionTest.interpret(404, "<html>404</html>")
        assertFalse(result.ok)
        assertTrue(result.message, result.message.contains("404"))
    }

    @Test
    fun badRequestSurfacesServerMessage() {
        // qwen 一类网关不认 response_format 时给的就是这种 400，必须把原因透出来。
        val body = """{"error":{"message":"'response_format' is not supported"}}"""
        val result = LlmConnectionTest.interpret(400, body)
        assertFalse(result.ok)
        assertTrue(result.message, result.message.contains("response_format"))
    }
}
