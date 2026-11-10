package com.afeicn.aiplayer

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 改名台账与下载记录编解码的单测。
 *
 * 台账要能回溯（原文件名 → 新文件名 → 剧名 → 季集号 → 来源）也要能撤销（按 batchId 取回这一批）；
 * 下载记录新增的 year / aliases / tidiedAt 三个字段必须对老库宽容：缺字段补默认值，不丢条目。
 */
class EpisodeRenameLogTest {

    private fun entry(index: Int, batchId: String = "tidy-1") = EpisodeRename(
        id = "id-$index",
        batchId = batchId,
        oldTitle = "1.0 全81集 庆余年全世界都以为我是废物太子 年代穿越",
        newTitle = "庆余年全世界都以为我是废物太子",
        oldEpisodeName = "第3集",
        newEpisodeName = "第3集",
        oldFileName = "1.0 全81集 庆余年全世界都以为我是废物太子 年代穿越 第3集.mp4",
        newFileName = "庆余年全世界都以为我是废物太子 第3集.mp4",
        folder = "庆余年全世界都以为我是废物太子",
        season = 0,
        episode = 3,
        sourceName = "极速源",
        at = 1_700_000_000_000L + index,
        fromAi = index % 2 == 0
    )

    @Test
    fun 台账一条记全_原名字新名字季集来源都在() {
        val decoded = EpisodeRenameCodec.decode(EpisodeRenameCodec.encode(listOf(entry(1)))).single()
        assertEquals(entry(1), decoded)
    }

    @Test
    fun 按批次取回与摘掉() {
        val all = listOf(entry(1), entry(2, batchId = "tidy-2"), entry(3))
        val decoded = EpisodeRenameCodec.decode(EpisodeRenameCodec.encode(all))
        assertEquals(listOf("id-1", "id-3"), decoded.filter { it.batchId == "tidy-1" }.map { it.id })
        assertEquals(listOf("id-2"), decoded.filter { it.batchId != "tidy-1" }.map { it.id })
    }

    @Test
    fun 台账里单条坏了只丢那一条() {
        val good = EpisodeRenameCodec.encodeEntry(entry(1))
        val broken = JSONObject().put("newTitle", "没有 id 的记录")
        val decoded = EpisodeRenameCodec.decode("[$good,$broken]")
        assertEquals(listOf("id-1"), decoded.map { it.id })
    }

    @Test
    fun 整段坏JSON返回空列表不抛异常() {
        assertEquals(emptyList<EpisodeRename>(), EpisodeRenameCodec.decode("not json"))
    }

    @Test
    fun 老下载记录缺新字段时补默认值() {
        // 本字段引入前落库的条目：没有 year / aliases / tidiedAt
        val legacy = JSONObject().apply {
            put("id", "old-1")
            put("title", "庆余年 第二季")
            put("url", "https://example.invalid/1.m3u8")
            put("episodeName", "第8集")
        }
        val item = OfflineItemCodec.decodeItem(legacy)
        assertEquals("", item.year)
        assertEquals(emptyList<String>(), item.aliases)
        assertEquals(0L, item.tidiedAt)
    }

    @Test
    fun 别名与整理时间能读回() {
        val stored = OfflineItem(
            id = "new-1",
            title = "庆余年",
            url = "https://example.invalid/1.m3u8",
            year = "2024",
            aliases = listOf("庆余年 第二季", "庆余年之大凉太子爷"),
            tidiedAt = 123L
        )
        val decoded = OfflineItemCodec.decodeItem(OfflineItemCodec.encodeItem(stored))
        assertEquals("2024", decoded.year)
        assertEquals(listOf("庆余年 第二季", "庆余年之大凉太子爷"), decoded.aliases)
        assertEquals(123L, decoded.tidiedAt)
    }

    @Test
    fun 改名后原名字进别名_干净剧名不当别名() {
        val dirty = OfflineItem(
            id = "alias-1",
            title = "庆余年 第二季[完结]",
            url = "https://example.invalid/1.m3u8"
        )
        val plan = EpisodeTitleRules.planBatch(listOf(dirty)).plans.single()
        // 别名保留原写法（比对时两边都会剥标记），新名不重复出现在别名里
        assertTrue(plan.aliases.contains("庆余年 第二季[完结]"))
        // 别名里不能再留一份新名，否则别名与新名互相抵消，匹配还是分不清
        assertFalse(plan.aliases.contains(plan.newTitle))
    }
}
