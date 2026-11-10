package com.afeicn.aiplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下载名字整理的单测。
 *
 * 命名规则：剧集 `<剧名>/<剧名> 第N集.mp4`、电影 `<片名>/<片名> (年份).mp4`；
 * 画质、来源、集数进度、类型词都不进名字。同时核对：规则挖不出名字才用模型兜底、
 * 撞名加后缀、非法字符与超长标题、整理过的条目不再二次改名。
 */
class EpisodeTitleRulesTest {

    private fun item(
        title: String,
        episodeName: String = "",
        episodeNumber: Int = 0,
        season: Int = 0,
        totalEpisodes: Int = 0,
        year: String = "",
        extension: String = "mp4",
        id: String = "id-" + title.hashCode(),
        tidiedAt: Long = 0L
    ): OfflineItem = OfflineItem(
        id = id,
        title = title,
        url = "https://example.invalid/$id.$extension",
        extension = extension,
        sourceName = "极速源",
        episodeName = episodeName,
        totalEpisodes = totalEpisodes,
        season = season,
        episodeNumber = episodeNumber,
        year = year,
        tidiedAt = tidiedAt
    )

    private fun planOf(item: OfflineItem, hints: Map<String, TidyHint> = emptyMap()) =
        EpisodeTitleRules.planBatch(listOf(item), hints).plans.single()

    @Test
    fun 正常剧集_按剧名与集号改名() {
        val source = item("庆余年 第二季", "第8集", episodeNumber = 8, totalEpisodes = 24, extension = "m3u8")
        val plan = planOf(source)
        assertEquals("庆余年", plan.newTitle)
        assertEquals("第8集", plan.newEpisodeName)
        assertEquals("庆余年", plan.folder)
        assertEquals("庆余年 S2 第8集.m3u8", plan.newFileName)
        // 改前那一栏按原名字同一套规则拼出来，对照表才看得出区别
        assertEquals("庆余年 第二季 S2 第8集.m3u8", plan.oldFileName)
        assertEquals(2, plan.season)
        assertEquals(8, plan.episode)
        assertFalse(plan.fromAi)
    }

    @Test
    fun 季只从标题识别时也进文件名() {
        val plan = planOf(item("我不是大师第2季", "第03集", episodeNumber = 3, totalEpisodes = 12))
        assertEquals("我不是大师", plan.newTitle)
        assertEquals("我不是大师 S2 第3集.mp4", plan.newFileName)
        assertEquals(2, plan.season)
    }

    @Test
    fun 电影_用片名加年份不带集号() {
        // 片名本来就干净的 movie 不需要改名，所以这里给一条带画质与类型词的
        val plan = planOf(item("HD 1080P 热辣滚烫 喜剧", totalEpisodes = 1, year = "2024"))
        assertEquals("热辣滚烫", plan.newTitle)
        assertEquals("热辣滚烫 (2024).mp4", plan.newFileName)
        // 电影没有集，集名留空，别拼出「第0集」
        assertEquals("", plan.newEpisodeName)
    }

    @Test
    fun 电影缺年份就只留片名() {
        assertEquals("热辣滚烫.mp4", planOf(item("HD 1080P 热辣滚烫", totalEpisodes = 1)).newFileName)
    }

    @Test
    fun 垃圾标题_规则能剥干净就不调模型() {
        // `$` 是 MacCMS 拼别名用的分隔符，Kotlin 字符串里要写成 ${'$'}
        val dirtyTitle = "1.0 全81集 庆余年全世界都以为我是废物太子${'$'}庆余年之大凉太子爷 年代穿越"
        val dirty = item(dirtyTitle, "第3集", episodeNumber = 3, totalEpisodes = 81)
        // 评分前缀、总集数、类型词、`$` 后面的别名都不留；带别名段说明这条根本不需要模型
        assertFalse(EpisodeTitleRules.needsModel(dirty))
        val plan = planOf(dirty)
        assertEquals("庆余年全世界都以为我是废物太子", plan.newTitle)
        assertEquals("庆余年全世界都以为我是废物太子 第3集.mp4", plan.newFileName)
        // 原名与别名段都要留下，选集面板拿源站脏标题比对「已下载」才认得出
        assertTrue(plan.aliases.contains(dirtyTitle))
        assertTrue(plan.aliases.contains("庆余年之大凉太子爷 年代穿越"))
    }

    @Test
    fun 只剩画质与集数时规则认不出_交给模型() {
        val junk = item("HD 1080P 更新至24集", episodeName = "第5集", totalEpisodes = 24)
        // 整条标题都是噪声：没有模型就只能不动它
        assertTrue(EpisodeTitleRules.needsModel(junk))
        assertEquals(0, EpisodeTitleRules.planBatch(listOf(junk)).plans.size)
        val hinted = planOf(
            junk,
            hints = mapOf(junk.title to TidyHint(raw = junk.title, series = "暗夜行者", season = 0, episode = 5))
        )
        assertEquals("暗夜行者", hinted.newTitle)
        assertEquals("暗夜行者 第5集.mp4", hinted.newFileName)
        assertTrue(hinted.fromAi)
    }

    @Test
    fun 模型给的集号不覆盖已落库的结构化集号() {
        val source = item("HD 更新至24集 暗夜行者", episodeNumber = 7, totalEpisodes = 24)
        val plan = planOf(
            source,
            hints = mapOf(source.title to TidyHint(raw = source.title, series = "暗夜行者", season = 0, episode = 9))
        )
        assertEquals("暗夜行者 第7集.mp4", plan.newFileName)
    }

    @Test
    fun 撞名加序号() {
        // 同一集来自两个源（URL 不同所以是两条记录），文件名不能撞
        val first = item("庆余年 第二季", "第8集", episodeNumber = 8, totalEpisodes = 24, id = "a")
        val second = item("庆余年 第二季", "第8集", episodeNumber = 8, totalEpisodes = 24, id = "b")
        val plans = EpisodeTitleRules.planBatch(listOf(first, second)).plans
        assertEquals("庆余年 S2 第8集.mp4", plans[0].newFileName)
        assertEquals("庆余年 S2 第8集 (2).mp4", plans[1].newFileName)
        // 库里已有的文件名也参与比对（本批之外的条目）
        val against = EpisodeTitleRules.planBatch(listOf(first), takenFileNames = setOf("庆余年 S2 第8集.mp4")).plans.single()
        assertEquals("庆余年 S2 第8集 (2).mp4", against.newFileName)
    }

    @Test
    fun 非法字符与超长标题都处理掉() {
        val plan = planOf(item("庆余年/导演剪辑:版*本?", "第1集", episodeNumber = 1, totalEpisodes = 12))
        assertEquals("庆余年 导演剪辑 版 本", plan.newTitle)
        assertTrue(plan.newFileName.isNotBlank())
        // 不能用「庆」重复 60 次：MediaTitle 会把重复段折叠掉，就测不到截断了
        val longTitle = "庆余年" + (1..40).joinToString("") { "第${it}季" }
        val long = planOf(item(longTitle, "第1集", episodeNumber = 1, totalEpisodes = 12))
        assertEquals(EpisodeTitleRules.MAX_SERIES_CHARS, long.newTitle.length)
        assertTrue(long.newFileName.toByteArray(Charsets.UTF_8).size <= EpisodeTitleRules.MAX_NAME_BYTES + 8)
    }

    @Test
    fun 已经整理过的条目不再改名() {
        val tidied = item("庆余年 第二季[完结]", "第8集", episodeNumber = 8, totalEpisodes = 24, tidiedAt = 123L)
        assertEquals(0, EpisodeTitleRules.planBatch(listOf(tidied)).plans.size)
    }

    @Test
    fun 名字本来就对的条目不出计划但算已整理() {
        val already = item("庆余年", "第8集", episodeNumber = 8, totalEpisodes = 24)
        val batch = EpisodeTitleRules.planBatch(listOf(already))
        assertEquals(0, batch.plans.size)
        assertEquals(setOf(already.id), batch.settledIds)
    }

    @Test
    fun 认不出名字的条目不标记_以后还能再认() {
        val junk = item("HD 1080P 更新至24集", totalEpisodes = 30)
        val batch = EpisodeTitleRules.planBatch(listOf(junk))
        assertEquals(setOf(junk.id), batch.unresolvedIds)
        assertFalse(batch.settledIds.contains(junk.id))
    }

    @Test
    fun 没有集号又不是电影时不改名() {
        // 已知 30 集却认不出集号：改成同一个名字会更糟，直接不动
        val source = item("庆余年 第二季", totalEpisodes = 30)
        assertEquals(0, EpisodeTitleRules.planBatch(listOf(source)).plans.size)
    }

    @Test
    fun 扩展名缺失时从URL兜底() {
        val noExtension = OfflineItem(id = "x", title = "庆余年", url = "https://example.invalid/a.m3u8")
        assertEquals("m3u8", EpisodeTitleRules.extensionOf(noExtension))
        assertEquals("庆余年 第1集.mp4", planOf(item("庆余年[完结]", "第1集", episodeNumber = 1, totalEpisodes = 12, extension = "")).newFileName)
    }

    @Test
    fun 撞名后缀只在需要时加() {
        assertEquals("庆余年 第8集.mp4", EpisodeTitleRules.uniqueFileName("庆余年 第8集.mp4", emptySet()))
        assertEquals("庆余年 第8集 (2).mp4", EpisodeTitleRules.uniqueFileName("庆余年 第8集.mp4", setOf("庆余年 第8集.mp4")))
        assertEquals(
            "庆余年 第8集 (3).mp4",
            EpisodeTitleRules.uniqueFileName("庆余年 第8集.mp4", setOf("庆余年 第8集.mp4", "庆余年 第8集 (2).mp4"))
        )
    }
}
