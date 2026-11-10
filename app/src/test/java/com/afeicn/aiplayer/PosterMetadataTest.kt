package com.afeicn.aiplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 海报元数据源的匹配与缓存规则（纯 JVM）。
 *
 * 重点是**防错贴**：这类接口的 `wd=` 是模糊匹配，实测同一个关键词会返回上千条不相干条目，
 * 还混着解说 / 预告 / 花絮和同名不同年的翻拍。认不准就不贴，退回原站图或占位图。
 */
class PosterMetadataTest {

    private fun vod(name: String, year: String = "", pic: String = "https://p/$name.jpg") =
        VodItem(vodName = name, vodPic = pic, vodYear = year)

    // ---------- 匹配 ----------

    @Test
    fun 同名多季时按查询里的季号选() {
        val candidates = listOf(
            vod("庆余年第一季", "2019"),
            vod("庆余年[电影解说]", "2019"),
            vod("庆余年第二季", "2024"),
            vod("2019腾讯视频星光盛典", "2019"),
            vod("大秦赋", "2020")
        )
        assertEquals("庆余年第一季", PosterMatchRules.pick("庆余年", "", candidates)?.vodName)
        assertEquals("庆余年第二季", PosterMatchRules.pick("庆余年 第二季", "2024", candidates)?.vodName)
    }

    @Test
    fun 解说与预告条目不与正片匹配() {
        val candidates = listOf(vod("庆余年[电影解说]", "2019"), vod("热辣滚烫预告片", "2024"))
        assertTrue(PosterMatchRules.isNoise("庆余年[电影解说]"))
        assertTrue(PosterMatchRules.isNoise("热辣滚烫 抢先预告"))
        assertFalse(PosterMatchRules.isNoise("热辣滚烫"))
        assertNull(PosterMatchRules.pick("庆余年", "2019", listOf(vod("庆余年[电影解说]", "2019"))))
        assertNull(PosterMatchRules.pick("热辣滚烫", "2024", candidates))
    }

    @Test
    fun 没有空格边界的包含式匹配一律拒绝() {
        // 「暗刃」与「暗刃觉醒」「奇门暗刃」是三部片，中间没有空格边界，贴错图比没图更糟
        val others = listOf(vod("暗刃觉醒", "2022"), vod("奇门暗刃", "2022"))
        assertNull(PosterMatchRules.pick("暗刃", "2018", others))
        assertEquals("暗刃", PosterMatchRules.pick("暗刃", "2018", others + vod("暗刃", "2018"))?.vodName)
    }

    @Test
    fun 年份差超过一年不采用() {
        assertNull(PosterMatchRules.pick("三体", "2023", listOf(vod("三体", "2016"))))
        // 只差一年算同一部（源站年份常差一年：上线年 vs 拍摄年）
        assertEquals("2022", PosterMatchRules.pick("三体", "2023", listOf(vod("三体", "2022")))?.vodYear)
    }

    @Test
    fun 片名里拼了年份也算同一部() {
        val candidates = listOf(vod("三体2023", "2023"), vod("三体", "2022"))
        assertEquals("三体2023", PosterMatchRules.pick("三体", "2023", candidates)?.vodName)
        assertEquals("三体", PosterMatchRules.matchKey("三体2023"))
    }

    @Test
    fun 年份更近的候选优先于原样同名() {
        // 同名翻拍最怕贴错图：写法更「像」但年份差一年的那条排在后面
        val candidates = listOf(vod("庆余年", "2023"), vod("庆余年第二季", "2024"))
        assertEquals("庆余年第二季", PosterMatchRules.pick("庆余年", "2024", candidates)?.vodName)
    }

    @Test
    fun 比对键剥季号状态标记与空白() {
        assertEquals("庆余年", PosterMatchRules.matchKey("庆余年 第二季"))
        assertEquals("我不是大师", PosterMatchRules.matchKey("我不是大师[全集]"))
        assertEquals("我不是大师", PosterMatchRules.matchKey("<font color=red>我不是大师</font>"))
        assertEquals("", PosterMatchRules.matchKey("   "))
    }

    @Test
    fun 没有海报的候选不选() {
        assertNull(PosterMatchRules.pick("庆余年", "", listOf(vod("庆余年", "2019", pic = ""))))
        assertNull(PosterMatchRules.pick("", "", listOf(vod("庆余年", "2019"))))
        assertNull(PosterMatchRules.pick("庆余年", "", emptyList()))
    }

    @Test
    fun 源站脏标题也能比对_多出来的按空格标签段() {
        // 搜索结果卡片上的真实标题长这样：评分 + 集数 + 片名 + 类型词
        val dirty = "1.0 15集全 三体 国产动漫"
        assertEquals("三体", PosterMatchRules.trunk(dirty))
        assertEquals("三体", PosterMatchRules.matchKey(dirty))
        val candidates = listOf(vod("毫不相干", "1990"), vod("三体", "2023"), vod("三体人", "2023"))
        assertEquals("三体", PosterMatchRules.pick(dirty, "", candidates)?.vodName)
        // 反过来候选带标签、查询干净，同样算一部
        assertEquals("三体 国产动漫", PosterMatchRules.pick("三体", "", listOf(vod("三体 国产动漫", "2023")))?.vodName)
        // 没有空格分隔的尾巴不是标签：《三体》与《三体人》是两部
        assertNull(PosterMatchRules.pick("三体", "", listOf(vod("三体人", "2023"))))
        // 空格后过长的那段更像副标题而不是类型标签，不认
        assertNull(PosterMatchRules.pick("三体", "", listOf(vod("三体 这张海报千万别贴错", "2023"))))
    }

    @Test
    fun 名字里拼的年份也参与年份判定() {
        // 模拟器实测：booksru 把年份写进标题（`2.0 已完结 斗罗大陆2021 国产剧`），年份字段是空的
        assertEquals("2021", PosterMatchRules.yearIn("2.0 已完结 斗罗大陆2021 国产剧"))
        // 元数据站那条是 2018 的动画版，贴给 2021 的真人版就是错图
        assertNull(PosterMatchRules.pick("斗罗大陆2021", "", listOf(vod("斗罗大陆", "2018"))))
        // 候选把年份拼在名字里也一样算
        assertNull(PosterMatchRules.pick("斗罗大陆", "2021", listOf(vod("斗罗大陆2018", "2018"))))
        assertEquals("斗罗大陆", PosterMatchRules.pick("斗罗大陆", "2019", listOf(vod("斗罗大陆", "2018")))?.vodName)
    }

    @Test
    fun 版本变体标记不与正片互贴() {
        // 模拟器实测：卡片 `1.0 第21集 凡人修仙传 重制版 中国动漫`，元数据站另有正片《凡人修仙传》
        assertNull(PosterMatchRules.pick("凡人修仙传 重制版", "", listOf(vod("凡人修仙传", "2023"))))
        assertNull(PosterMatchRules.pick("凡人修仙传", "", listOf(vod("凡人修仙传 重制版", "2023"))))
        assertNull(PosterMatchRules.pick("三体", "", listOf(vod("三体 剧场版", "2023"))))
        // 类型标签不受这条影响
        assertEquals("三体 国产动漫", PosterMatchRules.pick("三体", "", listOf(vod("三体 国产动漫", "2023")))?.vodName)
    }

    @Test
    fun 原样同名优先于只差季号() {
        val candidates = listOf(vod("庆余年 第二季", "2024"), vod("庆余年", "2019"))
        // 查询没有季信息时，原样同名的那条更可信
        assertEquals("庆余年", PosterMatchRules.pick("庆余年", "", candidates)?.vodName)
    }

    // ---------- 地址规范化 ----------

    @Test
    fun 填域名或整条接口地址都能拼出查询URL() {
        assertEquals("https://cj.lziapi.com/api.php/provide/vod/?ac=detail&wd=%E5%BA%86%E4%BD%99%E5%B9%B4",
            PosterSourceRules.searchUrl("https://cj.lziapi.com/", "庆余年"))
        // 用户直接把接口地址粘进来时不再叠一层 provide/vod
        val full = PosterSourceRules.searchUrl("https://a.com/api.php/provide/vod/?ac=detail&wd=x", "庆余年")
        assertEquals("https://a.com/api.php/provide/vod/?ac=detail&wd=%E5%BA%86%E4%BD%99%E5%B9%B4", full)
        assertEquals(1, Regex("provide/vod").findAll(full).count())
    }

    @Test
    fun 不是http地址就不收() {
        assertEquals("", PosterSourceRules.normalizeBase("cj.lziapi.com"))
        assertFalse(PosterSourceRules.isValidBase(""))
        assertTrue(PosterSourceRules.isValidBase("https://cj.lziapi.com"))
        assertEquals("cj.lziapi.com", PosterSourceRules.displayName("https://cj.lziapi.com/api.php"))
        assertTrue(PosterSourceRules.searchUrl("https://a.com", "").isEmpty())
    }

    // ---------- 缓存键 / TTL / 容量 ----------

    @Test
    fun 查缓存按同年到无年份依次退让() {
        assertEquals(
            listOf("庆余年|2024", "庆余年|2025", "庆余年|2023", "庆余年|"),
            PosterCacheRules.lookupKeys("庆余年", "2024")
        )
        assertEquals(listOf("庆余年|"), PosterCacheRules.lookupKeys("庆余年", ""))
        assertTrue(PosterCacheRules.lookupKeys("  ", "").isEmpty())
    }

    @Test
    fun 年份缺失时不参与年份判定() {
        assertNull(PosterCacheRules.yearGap("", "2024"))
        assertEquals(1, PosterCacheRules.yearGap("2023", "2024"))
        // 年份拼在名字里也能认
        assertEquals(0, PosterCacheRules.yearGap("2024  HD", "2024"))
    }

    @Test
    fun 命中长期有效_未命中只冷却一小时() {
        val now = 1_700_000_000_000L
        assertTrue(PosterCacheRules.hitFresh(now - 30L * 24 * 60 * 60 * 1000, now))
        assertFalse(PosterCacheRules.hitFresh(now - 91L * 24 * 60 * 60 * 1000, now))
        assertTrue(PosterCacheRules.missFresh(now - 59 * 60 * 1000, now))
        assertFalse(PosterCacheRules.missFresh(now - 61 * 60 * 1000, now))
    }

    @Test
    fun 落库超上限淘汰最旧的() {
        val entries = (1..PosterCacheRules.MAX_ENTRIES + 5).map {
            PosterCacheEntry(key = "k$it|", title = "t$it", year = "", pic = "p$it",
                matchedName = "", matchedYear = "", sourceBase = "", savedAt = it.toLong())
        }
        val kept = PosterCacheRules.trim(entries)
        assertEquals(PosterCacheRules.MAX_ENTRIES, kept.size)
        assertTrue(kept.none { it.savedAt <= 5L })
    }

    @Test
    fun 缓存编解码往返与坏数据容错() {
        val entry = PosterCacheEntry(
            key = "庆余年|2019", title = "庆余年", year = "", pic = "https://p/a.jpg",
            matchedName = "庆余年第一季", matchedYear = "2019", sourceBase = "https://cj.lziapi.com",
            playFrom = "lz,m3u8", playUrls = "第01集\$https://x", episodeCount = 27, savedAt = 123L
        )
        val round = PosterCacheCodec.decode(PosterCacheCodec.encode(listOf(entry)))
        assertEquals(listOf(entry), round)
        assertEquals(emptyList<PosterCacheEntry>(), PosterCacheCodec.decode("不是 JSON"))
        // 单条坏了只丢那一条；空键、既没图又不是 miss 的条目不算数
        val mixed = "[${PosterCacheCodec.encodeEntry(entry)},{\"pic\":\"orphan\"}," +
            "{\"key\":\"\",\"pic\":\"x\"},{\"key\":\"m|\",\"pic\":\"\",\"at\":9,\"miss\":true}]"
        val decoded = PosterCacheCodec.decode(mixed)
        assertEquals(2, decoded.size)
        assertNotNull(decoded.firstOrNull { it.miss })
    }
}
