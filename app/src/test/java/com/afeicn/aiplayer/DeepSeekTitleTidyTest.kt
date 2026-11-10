package com.afeicn.aiplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「下载完整理名字」的大模型兜底层单测：模型返回的 JSON → 片名/季/集。
 *
 * 闸门在解析侧：片名为空、片名超长（模型抄整段标题或写作文）都丢弃；
 * 季、集认不出必须是 0，让调用方退回规则结果，而不是造一个假集号。
 */
class DeepSeekTitleTidyTest {

    private val junk = "1.0 全81集 庆余年全世界都以为我是废物太子\$庆余年之大凉太子爷 年代穿越"

    @Test
    fun 正常解析片名与季集() {
        val raw = """{"items":[{"raw":"$junk","series":"庆余年 第二季","season":2,"episode":8}]}"""

        val hints = DeepSeekResponseParser.parseTidyHints(raw)

        assertEquals(1, hints.size)
        assertEquals(junk, hints[0].raw)
        assertEquals("庆余年 第二季", hints[0].series)
        assertEquals(2, hints[0].season)
        assertEquals(8, hints[0].episode)
    }

    @Test
    fun 片名为空或raw为空的条目丢弃() {
        val raw = """
            {"items":[
              {"raw":"","series":"庆余年","season":0,"episode":0},
              {"raw":"$junk","series":"   ","season":0,"episode":0},
              {"raw":"狂飙","series":"狂飙","season":0,"episode":1}
            ]}
        """.trimIndent()

        val hints = DeepSeekResponseParser.parseTidyHints(raw)

        assertEquals(1, hints.size)
        assertEquals("狂飙", hints[0].series)
    }

    @Test
    fun 片名超长视为模型在写作文() {
        // 模型把整段标题（含站名与类型词）原样抄回来，不是片名
        val long = "庆余年".repeat(30)
        val hints = DeepSeekResponseParser.parseTidyHints("""{"items":[{"raw":"$junk","series":"$long"}]}""")

        assertTrue(hints.isEmpty())
    }

    @Test
    fun 季集缺失或为负都当零() {
        val raw = """
            {"items":[
              {"raw":"A","series":"庆余年"},
              {"raw":"B","series":"狂飙","season":-1,"episode":null}
            ]}
        """.trimIndent()

        val hints = DeepSeekResponseParser.parseTidyHints(raw)

        assertEquals(2, hints.size)
        assertEquals(0, hints[0].season)
        assertEquals(0, hints[0].episode)
        assertEquals(0, hints[1].season)
        assertEquals(0, hints[1].episode)
    }

    @Test
    fun 代码围栏与裸数组都能解析() {
        val fenced = "```json\n{\"items\":[{\"raw\":\"A\",\"series\":\"庆余年\",\"episode\":3}]}\n```"
        val bare = "[{\"raw\":\"A\",\"series\":\"庆余年\",\"episode\":3}]"

        val fromFence = DeepSeekResponseParser.parseTidyHints(fenced)
        val fromBare = DeepSeekResponseParser.parseTidyHints(bare)

        assertEquals(1, fromFence.size)
        assertEquals(fromFence[0], fromBare[0])
        assertEquals(3, fromFence[0].episode)
    }

    @Test
    fun 片名里的多余空白折叠成一个空格() {
        val hints = DeepSeekResponseParser.parseTidyHints("""{"items":[{"raw":"A","series":"庆余年   第二季"}]}""")

        assertEquals("庆余年 第二季", hints[0].series)
    }

    @Test
    fun 同一条raw去重保留第一条() {
        val raw = """
            {"items":[
              {"raw":"$junk","series":"庆余年","episode":8},
              {"raw":"$junk","series":"大凉太子爷","episode":9}
            ]}
        """.trimIndent()

        val hints = DeepSeekResponseParser.parseTidyHints(raw)

        assertEquals(1, hints.size)
        assertEquals("庆余年", hints[0].series)
    }

    @Test
    fun 模型回填的raw首尾多空格时只trim不改内容() {
        // 模型常顺手加一个空格；两边都 trim 才对得上，但中间内容不替它改
        val hints = DeepSeekResponseParser.parseTidyHints("""{"items":[{"raw":"  A  B  ","series":"庆余年"}]}""")

        assertEquals(1, hints.size)
        assertEquals("A  B", hints[0].raw)
    }

    @Test
    fun 假transport能拿到结果且整批只送一次() {
        var calls = 0
        var sentUser = ""
        val transport = LlmTransport { _, userPrompt, _, _ ->
            calls++
            sentUser = userPrompt
            """{"items":[{"raw":"A","series":"庆余年","episode":8},{"raw":"B","series":"狂飙","episode":1}]}"""
        }
        val client = DeepSeekClient(transport, apiKey = "sk-test", model = "deepseek-chat")

        val hints = client.extractTidyHints(listOf("A", "B"))

        assertEquals(2, hints.size)
        assertEquals("庆余年", hints[0].series)
        // 同一批只调一次模型
        assertEquals(1, calls)
        // 标题逐行编号送出，raw 要照抄原文
        assertTrue(sentUser.contains("1. A") && sentUser.contains("2. B"))
    }

    @Test
    fun key为空或标题为空都不发请求() {
        var calls = 0
        val transport = LlmTransport { _, _, _, _ -> calls++; """{"items":[{"raw":"A","series":"庆余年"}]}""" }
        val noKey = DeepSeekClient(transport, apiKey = "", model = "deepseek-chat")
        val noTitles = DeepSeekClient(transport, apiKey = "sk-test", model = "deepseek-chat")

        assertTrue(noKey.extractTidyHints(listOf("A")).isEmpty())
        assertTrue(noTitles.extractTidyHints(emptyList()).isEmpty())
        assertFalse("不该发请求", calls > 0)
    }

    @Test
    fun 模型返回非JSON时退回空() {
        val transport = LlmTransport { _, _, _, _ -> "这部剧应该是《庆余年》" }
        val client = DeepSeekClient(transport, apiKey = "sk-test", model = "deepseek-chat")

        assertTrue(client.extractTidyHints(listOf(junk)).isEmpty())
    }
}
