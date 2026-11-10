package com.afeicn.aiplayer

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 搜索结果卡片「集数」文案的单测。
 * 覆盖 remarks 带集数、remarks 只有线路条数可退、两头都缺、以及带「第」「空格」
 * 「完结」等脏写法时的降级：缺数据必须是空串，让卡片整行不出现。
 */
class SearchCardFactsTest {

    private val source = OnlineVideoSource(id = "demo", name = "演示源", base = "https://example.invalid")

    private fun vod(
        aggregatedRemarks: String = "",
        vararg hits: Pair<String, Int>
    ): AggregatedVod = AggregatedVod(
        name = "庆余年 第二季",
        pic = "",
        year = "2024",
        area = "大陆",
        remarks = aggregatedRemarks,
        hits = hits.map { (remark, lineCount) ->
            SourceHit(
                source,
                VodItem(
                    vodName = "庆余年 第二季",
                    vodRemarks = remark,
                    playGroups = if (lineCount > 0) {
                        listOf(VodPlayGroup("正片", (1..lineCount).map { VodPlayLine("第 $it 集", "https://example.invalid/$it") }))
                    } else emptyList()
                )
            )
        }
    )

    @Test
    fun remarkEpisodeLabel_三种话术都补空格() {
        assertEquals("更新至 24 集", SearchCardFacts.remarkEpisodeLabel(vod(hits = arrayOf("更新至24集" to 0))))
        assertEquals("全 40 集", SearchCardFacts.remarkEpisodeLabel(vod(hits = arrayOf("全40集" to 0))))
        assertEquals("共 12 集", SearchCardFacts.remarkEpisodeLabel(vod(hits = arrayOf("共12集" to 0))))
    }

    @Test
    fun remarkEpisodeLabel_脏写法先清洗再判() {
        // 「第」「空格」是各源常见写法，去掉后才认得出集数
        assertEquals("更新至 8 集", SearchCardFacts.remarkEpisodeLabel(vod(hits = arrayOf(" 更新至 8 集 " to 0))))
        assertEquals("8集", SearchCardFacts.remarkEpisodeLabel(vod(hits = arrayOf("第8集" to 0))))
        // 话术不是这三种（「完结24集」），照源原文显示，不替它编话术
        assertEquals("完结24集", SearchCardFacts.remarkEpisodeLabel(vod(hits = arrayOf("完结24集" to 0))))
    }

    @Test
    fun remarkEpisodeLabel_不带集数的remarks不算集数() {
        assertEquals("", SearchCardFacts.remarkEpisodeLabel(vod(hits = arrayOf("HD" to 0))))
        assertEquals("", SearchCardFacts.remarkEpisodeLabel(vod(hits = arrayOf("完结" to 0))))
        assertEquals("", SearchCardFacts.remarkEpisodeLabel(vod(hits = arrayOf("" to 0))))
    }

    @Test
    fun remarkEpisodeLabel_任一个源带集数就取到() {
        val merged = vod(hits = arrayOf("" to 0, "全 30 集" to 0, "更新至 30 集" to 0))
        assertEquals("全 30 集", SearchCardFacts.remarkEpisodeLabel(merged))
    }

    @Test
    fun remarkEpisodeLabel_只有聚合remarks时也能出集数() {
        // 推荐位从持久化数据读，remarks 在聚合字段上、hits 里可能没带
        assertEquals("更新至 20 集", SearchCardFacts.remarkEpisodeLabel(vod("更新至 20 集")))
    }

    @Test
    fun episodeLabel_remarks优先于线路条数() {
        assertEquals("全 40 集", SearchCardFacts.episodeLabel(vod(hits = arrayOf("全40集" to 12))))
    }

    @Test
    fun episodeLabel_没有remarks时退回线路条数() {
        // 多个线路分组取集数最多的那一组，不会被「备用线路只有 1 集」拉低
        val item = VodItem(
            vodName = "庆余年 第二季",
            playGroups = listOf(
                VodPlayGroup("备用", listOf(VodPlayLine("第 1 集", "https://example.invalid/1"))),
                VodPlayGroup("正片", (1..42).map { VodPlayLine("第 $it 集", "https://example.invalid/$it") })
            )
        )
        val merged = AggregatedVod("庆余年 第二季", "", "", "", "", listOf(SourceHit(source, item)))
        assertEquals("共 42 集", SearchCardFacts.episodeLabel(merged))
    }

    @Test
    fun episodeLabel_两头都缺返回空串() {
        // HTML 搜索结果只拿到详情页地址，remarks 与线路都没有：不能显示假的「共 0 集」
        assertEquals("", SearchCardFacts.episodeLabel(vod(hits = arrayOf("" to 0))))
        assertEquals("", SearchCardFacts.episodeLabel(vod()))
    }
}
