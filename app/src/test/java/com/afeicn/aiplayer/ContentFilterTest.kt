package com.afeicn.aiplayer

import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内容筛选的判定测试。
 *
 * 命中侧的样本来自 2026-12-30 的逐源取证（`/tmp/srccheck/content_probe.py`）；
 * 不误伤一侧同样是实测样本——「愤怒的伦理学」「少妇恋情」「成人礼」这些正片当年就是
 * 因为词表太宽被误拦的典型，所以每条都钉在测试里。
 */
class ContentFilterTest {

    private fun item(
        name: String,
        type: String = "",
        remarks: String = "",
        labels: List<String> = emptyList()
    ) = VodItem(
        vodName = name,
        typeName = type,
        vodRemarks = remarks,
        playGroups = labels.map { VodPlayGroup(it, listOf(VodPlayLine("正片", "https://x/1.m3u8"))) }
    )

    @Test
    fun `站点标在分类里的成人内容被拦`() {
        assertNotNull(ContentFilter.reason(item("某部剧", type = "伦理片")))
        assertNotNull(ContentFilter.reason(item("某部剧", type = "国产自拍")))
        assertNotNull(ContentFilter.reason(item("某部剧", type = "麻豆视频")))
    }

    @Test
    fun `线路名里的成人分类同样拦`() {
        val reason = ContentFilter.reason(item("某部剧", labels = listOf("国产自拍")))
        assertNotNull(reason)
        assertTrue(reason!!.contains("分类"))
    }

    @Test
    fun `片名里的明确成人词被拦`() {
        assertNotNull(ContentFilter.reason(item("某某无码版")))
        assertNotNull(ContentFilter.reason(item("探花某某某")))
        assertNotNull(ContentFilter.reason(item("高清无码完整版")))
    }

    @Test
    fun `备注里的成人词被拦`() {
        assertNotNull(ContentFilter.reason(item("某部剧", remarks = "伦理三级")))
    }

    @Test
    fun `分类导航被当结果返回时拦掉`() {
        assertNotNull(ContentFilter.reason(item("东南亚")))
        assertNotNull(ContentFilter.reason(item("中文字幕")))
        // 片名里带这些词的正片不受影响
        assertNull(ContentFilter.reason(item("古灵精怪东南亚")))
    }

    @Test
    fun `正常片名不被词表误伤`() {
        val normal = listOf(
            item("愤怒的伦理学", type = "恐怖片"),
            item("少妇恋情", type = "剧情片"),
            item("不良少妇", type = "喜剧片"),
            item("成人礼", type = "剧情片"),
            item("主播女孩重度依赖", type = "记录片"),
            item("非常私人东南亚", type = "综艺"),
            item("性爱自修室 第二季", type = "海外剧"),
            item("仙逆", type = "动漫")
        )
        normal.forEach { assertNull("${it.vodName} 不该被拦：${ContentFilter.reason(it)}", ContentFilter.reason(it)) }
    }

    @Test
    fun `点号规避的写法照样拦`() {
        // 成人标题爱用点号拆开敏感词（取证里「性服.务」「享.受」「无.套」都是这种）
        assertNotNull(ContentFilter.reason(item("湾湾女主播给路人免费性服.务", type = "精品推荐")))
        assertNotNull(ContentFilter.reason(item("骚宝舞蹈老师的同学打着按摩的旗号享.受", type = "精品推荐")))
        assertNotNull(ContentFilter.reason(item("水汪汪无.套爆操", type = "精品推荐")))
    }

    @Test
    fun `云端加词后新词被拦`() {
        ContentFilter.configure(ContentFilterRules(categoryAdd = listOf("黑料不打烊")))
        assertNotNull(ContentFilter.reason(item("某部剧", type = "黑料不打烊")))
    }

    @Test
    fun `云端撤词后内置词放行`() {
        // 线上误杀一部正片时的远程出口：撤掉那个词，不用发版。
        assertNotNull(ContentFilter.reason(item("某某人妻某某")))
        ContentFilter.configure(ContentFilterRules(titleRemove = listOf("人妻"), categoryRemove = listOf("人妻")))
        assertNull(ContentFilter.reason(item("某某人妻某某")))
    }

    @Test
    fun `云端词表不影响误伤样本`() {
        ContentFilter.configure(ContentFilterRules(titleAdd = listOf("黑料", "网曝")))
        assertNull(ContentFilter.reason(item("愤怒的伦理学", type = "恐怖片")))
        assertNull(ContentFilter.reason(item("少妇恋情", type = "剧情片")))
    }

    @After
    fun `恢复内置词表`() {
        // 词表是进程级状态，不还原会串到别的用例。
        ContentFilter.resetToDefaults()
    }

    @Test
    fun `聚合层把不适宜条目挡在卡片外`() {
        val source = OnlineVideoSource(id = "a", name = "源A", base = "http://a.example.com")
        val hits = listOf(
            SourceHit(source, item("仙逆", type = "动漫")),
            SourceHit(source, item("伦理三级某片", type = "伦理片"))
        )

        val names = VodAggregator.aggregate(hits).map { it.name }

        assertTrue(names.contains("仙逆"))
        assertTrue("不适宜条目没被聚合层挡掉：$names", names.none { it.contains("伦理") })
    }
}
