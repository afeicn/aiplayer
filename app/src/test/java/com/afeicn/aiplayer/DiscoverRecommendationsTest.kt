package com.afeicn.aiplayer

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoverRecommendationsTest {

    private fun source(id: String) =
        OnlineVideoSource(id = id, name = id, base = "http://$id.example.com", referer = "", userAgent = "")

    private fun card(name: String, pic: String = "", year: String = "", vararg sourceIds: String) =
        AggregatedVod(
            name = name,
            pic = pic,
            year = year,
            area = "",
            remarks = "",
            hits = sourceIds.map { SourceHit(source(it), VodItem(vodName = name, vodPic = pic, vodYear = year)) }
        )

    @Test
    fun hotSearchListIsCuratedAndBounded() {
        val display = HotSearchCatalog.display()

        assertEquals(HotSearchCatalog.DISPLAY_COUNT, display.size)
        assertTrue(display.all { it.isNotBlank() })
        assertEquals(display.size, display.distinct().size)
    }

    @Test
    fun recommendationSeedsAreCuratedAndNeverReuseHotSearchWords() {
        val pool = RecommendationSeeds.pool

        assertTrue(pool.all { it.isNotBlank() })
        assertEquals(pool.size, pool.distinct().size)
        // 推荐流与热搜用同一批词时，「为你推荐」只是把热搜那 6 条重渲染一遍——这条约束钉死两者脱钩。
        assertTrue(pool.intersect(HotSearchCatalog.keywords.toSet()).isEmpty())

        // 预取从池子里随机抽：条数固定、不重复、都在池子内。
        val picked = RecommendationSeeds.prefetch(Random(7))
        assertEquals(RecommendationSeeds.PICK_COUNT, picked.size)
        assertEquals(picked.size, picked.distinct().size)
        assertTrue(picked.all { it in pool })
    }

    @Test
    fun seedFingerprintCoversWholePool() {
        val stamp = RecommendationSeeds.fingerprint()

        // 指纹要含每一条种子：改池子里任何一个字，旧缓存就该判失配作废，不能继续端旧卡片。
        RecommendationSeeds.pool.forEach { assertTrue(stamp.contains(it)) }
        assertEquals(RecommendationSeeds.fingerprint(), stamp)
    }

    @Test
    fun cacheOnlyReusedForSameSeedPool() {
        assertTrue(RecommendationRules.cacheMatchesSeeds("a|b", "a|b"))
        assertFalse(RecommendationRules.cacheMatchesSeeds("a|b", "a|c"))
        // 老版本落盘时没记指纹：一律作废。
        assertFalse(RecommendationRules.cacheMatchesSeeds(null, "a|b"))
    }

    @Test
    fun noEnabledSourcesSkipsPrefetch() {
        assertFalse(RecommendationRules.shouldPrefetch(0))
        assertTrue(RecommendationRules.shouldPrefetch(1))
    }

    @Test
    fun mergeDedupesSameTitleAcrossKeywords() {
        // 「庆余年」和「庆余年 第二季」两次搜索命中同一部剧，源数不能重复计数。
        val groupA = listOf(card("庆余年", pic = "https://p/a.jpg", year = "2024", sourceIds = arrayOf("s1", "s2")))
        val groupB = listOf(card("庆余年", pic = "https://p/a.jpg", year = "2024", sourceIds = arrayOf("s2", "s3")))

        val merged = RecommendationRules.merge(listOf(groupA, groupB))

        assertEquals(1, merged.size)
        assertEquals(3, merged[0].sourceCount)
    }

    @Test
    fun mergePutsCoveredCardsFirst() {
        val rich = card("有封面", pic = "https://p/a.jpg", year = "2020", sourceIds = arrayOf("s1"))
        val bare = card("无封面", pic = "", year = "2026", sourceIds = arrayOf("s1", "s2", "s3"))

        val merged = RecommendationRules.merge(listOf(listOf(bare), listOf(rich)))

        assertEquals(listOf("有封面", "无封面"), merged.map { it.name })
    }

    @Test
    fun mergeSortsBySourceCountThenYear() {
        val few = card("少源", pic = "https://p/1.jpg", year = "2026", sourceIds = arrayOf("s1"))
        val oldMany = card("多源旧", pic = "https://p/2.jpg", year = "2015", sourceIds = arrayOf("s1", "s2"))
        val newMany = card("多源新", pic = "https://p/3.jpg", year = "2025", sourceIds = arrayOf("s1", "s2"))

        val merged = RecommendationRules.merge(listOf(listOf(few, oldMany, newMany)))

        assertEquals(listOf("多源新", "多源旧", "少源"), merged.map { it.name })
    }

    @Test
    fun mergeCapsCardsFromASingleSeed() {
        // 搜「仙逆」这类词，源站会把正片和多部剧场版一起吐回来：一个种子的变体不能占满整屏推荐。
        val oneSeed = listOf(
            card("仙逆", pic = "https://p/1.jpg", year = "2023", sourceIds = arrayOf("s1", "s2")),
            card("仙逆剧场版 神临之战", pic = "https://p/2.jpg", year = "2025", sourceIds = arrayOf("s1")),
            card("仙逆剧场版 弑仙之战", pic = "https://p/3.jpg", year = "2026", sourceIds = arrayOf("s1")),
            card("仙逆番外", pic = "https://p/4.jpg", year = "2024", sourceIds = arrayOf("s1")),
            card("仙逆 第二季", pic = "https://p/5.jpg", year = "2022", sourceIds = arrayOf("s1"))
        )
        val otherSeed = listOf(card("小城良方", pic = "https://p/6.jpg", year = "2026", sourceIds = arrayOf("s1")))

        val merged = RecommendationRules.merge(listOf(oneSeed, otherSeed), limit = 8)

        assertEquals(
            listOf("仙逆", "仙逆剧场版 弑仙之战", "小城良方", "仙逆剧场版 神临之战"),
            merged.map { it.name }
        )
        assertEquals(RecommendationRules.MAX_PER_SEED, merged.count { it.name.startsWith("仙逆") })
    }

    @Test
    fun mergeDropsAnnotatedDuplicateButKeepsSeasonsApart() {
        val sameShow = listOf(
            card("此刻的生活", pic = "https://p/1.jpg", year = "2026", sourceIds = arrayOf("s1", "s2")),
            card("此刻的生活[全集]", pic = "https://p/2.jpg", year = "2026", sourceIds = arrayOf("s1"))
        )
        assertEquals(listOf("此刻的生活"), RecommendationRules.merge(listOf(sameShow)).map { it.name })

        // 括号里是季名时不剥：两部剧不能合成一张卡。
        val seasons = listOf(
            card("庆余年[第一季]", pic = "https://p/3.jpg", year = "2019", sourceIds = arrayOf("s1")),
            card("庆余年[第二季]", pic = "https://p/4.jpg", year = "2024", sourceIds = arrayOf("s1"))
        )
        assertEquals(2, RecommendationRules.merge(listOf(seasons)).size)
    }

    @Test
    fun mergeCapsAtLimitAndIgnoresEmptyGroups() {
        val groups = (1..20).map { i -> listOf(card("剧$i", pic = "https://p/$i.jpg", year = "2020", sourceIds = arrayOf("s1"))) }

        val merged = RecommendationRules.merge(groups)

        assertEquals(RecommendationRules.MAX_CARDS, merged.size)
        assertTrue(RecommendationRules.merge(emptyList()).isEmpty())
        assertTrue(RecommendationRules.merge(listOf(emptyList(), emptyList())).isEmpty())
    }

    // ==================== matchByTitle：搜索落空时的推荐流本地匹配 ====================

    @Test
    fun matchByTitle_带标记同名精确命中() {
        // 真机场景：推荐卡「三体[第一季全]」，用户搜「三体[第一季全]」源上搜不到。
        val recs = listOf(card("庆余年"), card("三体[第一季全]"))
        assertEquals(
            listOf("三体[第一季全]"),
            RecommendationRules.matchByTitle(recs, "三体[第一季全]").map { it.name }
        )
        // 剥标记后同名也算：搜「三体」主干命中带标记卡。
        assertEquals(
            listOf("三体[第一季全]"),
            RecommendationRules.matchByTitle(recs, "三体（第一季）").map { it.name }
        )
    }

    @Test
    fun matchByTitle_空格分段全含即命中() {
        // 「斗罗大陆 剑道尘心」不是任何卡片的同名，但两段都出现在「斗罗大陆剧场版 剑道尘心」里。
        val recs = listOf(card("斗罗大陆剧场版 剑道尘心"), card("斗罗大陆"), card("剑来"))
        assertEquals(
            listOf("斗罗大陆剧场版 剑道尘心"),
            RecommendationRules.matchByTitle(recs, "斗罗大陆 剑道尘心").map { it.name }
        )
    }

    @Test
    fun matchByTitle_分段不全或空输入不命中() {
        val recs = listOf(card("斗罗大陆剧场版 剑道尘心"))
        // 只命中一段不算，避免「斗罗大陆」把整条推荐流都捞出来。
        assertTrue(RecommendationRules.matchByTitle(recs, "斗罗大陆 佩曦").isEmpty())
        assertTrue(RecommendationRules.matchByTitle(recs, "").isEmpty())
        assertTrue(RecommendationRules.matchByTitle(emptyList(), "斗罗大陆").isEmpty())
    }

    // ==================== 缓存与节流：别每次冷启动都打订阅源 ====================

    @Test
    fun cacheFreshOnlyWithinTtl() {
        val now = 10_000_000L
        assertFalse(RecommendationRules.cacheFresh(0L, now))
        assertTrue(RecommendationRules.cacheFresh(now - 1_000L, now))
        assertFalse(RecommendationRules.cacheFresh(now - RecommendationRules.CACHE_TTL_MS, now))
        assertFalse(RecommendationRules.cacheFresh(now - RecommendationRules.CACHE_TTL_MS - 1, now))
    }

    @Test
    fun emptyAttemptCoolsDownOnlyWhenLastFetchFoundNothing() {
        val now = 10_000_000L
        // 上次拉空且没过冷却期 → 不重试。
        assertTrue(RecommendationRules.inEmptyCooldown(now - 1_000L, 0, now))
        // 冷却结束 → 可以再试。
        assertFalse(RecommendationRules.inEmptyCooldown(now - RecommendationRules.EMPTY_COOLDOWN_MS, 0, now))
        // 上次有结果不叫冷却（复用由缓存 TTL 管）。
        assertFalse(RecommendationRules.inEmptyCooldown(now - 1_000L, 3, now))
        // 从没拉过。
        assertFalse(RecommendationRules.inEmptyCooldown(0L, 0, now))
    }

    @Test
    fun codecRoundTripKeepsCardAndHits() {
        val original = listOf(
            card("庆余年", pic = "https://p/a.jpg", year = "2024", sourceIds = arrayOf("s1", "s2"))
        ).map { c ->
            c.copy(
                hits = c.hits.map {
                    it.copy(
                        item = it.item.copy(
                            playGroups = listOf(VodPlayGroup("正片", listOf(VodPlayLine("第01集", "https://v/1.m3u8"))))
                        ),
                        detailUrl = "https://d/1.html"
                    )
                }
            )
        }

        val decoded = RecommendationCodec.decode(RecommendationCodec.encode(original)) { id -> source(id) }

        assertEquals(1, decoded.size)
        assertEquals("庆余年", decoded[0].name)
        assertEquals("https://p/a.jpg", decoded[0].pic)
        assertEquals(2, decoded[0].sourceCount)
        assertEquals("https://v/1.m3u8", decoded[0].hits.first().item.playGroups.single().lines.single().url)
        assertEquals("https://d/1.html", decoded[0].hits.first().detailUrl)
    }

    @Test
    fun codecDropsCardsWhoseSourcesAreGone() {
        val cards = listOf(card("庆余年", sourceIds = arrayOf("s1")))

        val decoded = RecommendationCodec.decode(RecommendationCodec.encode(cards)) { null }

        assertTrue(decoded.isEmpty())
    }
}
