package com.afeicn.aiplayer

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLEncoder

/**
 * 海报元数据查询的编排层（纯 JVM，假 prefs + 假取数）。
 *
 * 要守住的是「别把补图变成打站」：命中缓存不再联网、没匹配上短期内不再联网、
 * 同一部剧并发查询只发一次、开关关掉就一个请求都不发、取数炸了也不能把列表带崩。
 */
class PosterMetadataLookupTest {

    private class FakePrefs : StringPreferences {
        val values = mutableMapOf<String, String>()
        val flags = mutableMapOf<String, Boolean>()
        override fun get(key: String): String? = values[key]
        override fun put(key: String, value: String) { values[key] = value }
        override fun flag(key: String, defaultValue: Boolean): Boolean = flags[key] ?: defaultValue
        override fun setFlag(key: String, value: Boolean) { flags[key] = value }
    }

    /** 假取数：记次数、记 URL，可抛异常，可加延时（撞并发去重用）。 */
    private class FakeFetcher(private val body: () -> String, private val delayMs: Long = 0L) : PosterTextFetcher {
        var calls = 0
        var lastUrl = ""
        override fun fetch(url: String, headers: Map<String, String>): String {
            calls++
            lastUrl = url
            if (delayMs > 0) Thread.sleep(delayMs)
            return body()
        }
    }

    private fun cms(vararg items: Triple<String, String, String>): String {
        val list = JSONArray()
        items.forEach { (name, year, pic) ->
            list.put(JSONObject()
                .put("vod_name", name).put("vod_year", year).put("vod_pic", pic)
                .put("vod_play_from", "linen,backup")
                .put("vod_play_url", (1..40).joinToString("#") { "第%02d集${'$'}https://v/x$it".format(it) }))
        }
        return JSONObject().put("list", list).toString()
    }

    private class Harness(fetcher: FakeFetcher, clock: () -> Long = System::currentTimeMillis) {
        val sources = PosterSourceStore(FakePrefs())
        private val cache = PosterCacheStore(FakePrefs())
        val repository = PosterMetadataRepository(sources, cache, fetcher, clock)
        fun stored(): List<PosterCacheEntry> = cache.all()
    }

    private val hitBody = { cms(Triple("庆余年第一季", "2019", "https://p/a.jpg")) }

    @Test
    fun 命中一次之后长期复用缓存() = runBlocking {
        val fetcher = FakeFetcher(hitBody)
        val h = Harness(fetcher)
        repeat(3) { assertEquals("https://p/a.jpg", h.repository.poster("庆余年", "2019")) }
        assertEquals(1, fetcher.calls)
        // 年份差一年走退让，仍算同一条缓存
        assertEquals("https://p/a.jpg", h.repository.poster("庆余年", "2020"))
        assertEquals(1, fetcher.calls)
        // 差两年就不算同一部：宁可重查一次、贴不上也不用它
        assertEquals("", h.repository.poster("庆余年", "2021"))
        assertEquals(2, fetcher.calls)
    }

    @Test
    fun 只读缓存时不联网() = runBlocking {
        val fetcher = FakeFetcher(hitBody)
        val h = Harness(fetcher)
        assertEquals("", h.repository.cachedPic("庆余年", "2019"))
        assertEquals(0, fetcher.calls)
        assertEquals("https://p/a.jpg", h.repository.poster("庆余年", "2019"))
        assertEquals("https://p/a.jpg", h.repository.cachedPic("庆余年", "2019"))
        assertEquals(1, fetcher.calls)
    }

    @Test
    fun 同一部剧的并发查询只发一次请求() = runBlocking {
        val fetcher = FakeFetcher(hitBody, delayMs = 60)
        val h = Harness(fetcher)
        val pics = mutableListOf<String>()
        coroutineScope {
            repeat(5) {
                launch { pics += h.repository.poster("庆余年", "2019") }
            }
        }
        assertEquals(1, fetcher.calls)
        assertEquals(listOf("https://p/a.jpg"), pics.distinct())
    }

    @Test
    fun 没匹配上就短期冷却_过期后再试() = runBlocking {
        var now = 1_700_000_000_000L
        val fetcher = FakeFetcher({ cms(Triple("毫不相干", "1990", "https://p/x.jpg")) })
        val h = Harness(fetcher, { now })
        assertEquals("", h.repository.poster("庆余年", "2019"))
        assertEquals("", h.repository.poster("庆余年", "2019"))
        assertEquals(1, fetcher.calls)
        // 冷却一小时，过期后允许再认一次（源站可能补了条目）
        now += PosterCacheRules.MISS_TTL_MS + 1
        assertEquals("", h.repository.poster("庆余年", "2019"))
        assertEquals(2, fetcher.calls)
    }

    @Test
    fun 开关关掉或地址停用都不发请求() = runBlocking {
        val masterOff = FakeFetcher(hitBody)
        val off = Harness(masterOff)
        off.sources.setEnabled(false)
        assertEquals("", off.repository.poster("庆余年", "2019"))
        assertEquals(0, masterOff.calls)

        val allDisabled = FakeFetcher(hitBody)
        val other = Harness(allDisabled)
        // 地址停用由清单标（云端临时下线某个地址），本机界面没有这个开关
        other.sources.replaceCatalogSources(other.sources.sources().map { it.copy(enabled = false) })
        assertEquals("", other.repository.poster("庆余年", "2019"))
        assertEquals(0, allDisabled.calls)
    }

    @Test
    fun 取数异常不波及列表只当没海报() = runBlocking {
        val fetcher = FakeFetcher({ throw IllegalStateException("HTTP 503") })
        val h = Harness(fetcher)
        assertEquals("", h.repository.poster("庆余年", "2019"))
        // 失败也进冷却，不再对同一个名字狂打
        assertEquals("", h.repository.poster("庆余年", "2019"))
        assertEquals(1, fetcher.calls)
    }

    @Test
    fun 查询URL用剧名主干_备用线路截断落库() = runBlocking {
        val fetcher = FakeFetcher(hitBody)
        val h = Harness(fetcher)
        // 卡片标题带状态标记时，打出去的关键词只用剧名主干
        assertEquals("https://p/a.jpg", h.repository.poster("庆余年[完结]", "2019"))
        assertTrue(fetcher.lastUrl.endsWith("wd=%E5%BA%86%E4%BD%99%E5%B9%B4"))
        val entry = h.stored().single()
        assertEquals("庆余年第一季", entry.matchedName)
        assertEquals("linen,backup", entry.playFrom)
        assertEquals(40, entry.episodeCount)
        // 整串 vod_play_url 有 40 集，落库只留前几条并截断（本次存而不用）
        assertEquals(3, entry.playUrls.lines().size)
        assertTrue(entry.playUrls.length <= PosterCacheRules.MAX_PLAY_URL_CHARS)
    }

    @Test
    fun 源站脏标题只把剧名主干当关键词() = runBlocking {
        val fetcher = FakeFetcher({ cms(Triple("三体", "2023", "https://p/sanji.jpg")) })
        val h = Harness(fetcher)
        // 卡片上那串标题是 `评分 集数 片名 类型词`，原样当关键词一条也搜不到
        assertEquals("https://p/sanji.jpg", h.repository.poster("1.0 15集全 三体 国产动漫", "2023"))
        assertTrue(fetcher.lastUrl.endsWith("wd=%E4%B8%89%E4%BD%93"))
        assertEquals("三体|2023", h.stored().single().key)
    }

    @Test
    fun 集数完结标记与前缀括号注解都不进关键词() = runBlocking {
        // 模拟器实测这两条真会被当成关键词（`第39集` / `正片`），切不干净就一条也搜不到
        val first = FakeFetcher({ cms(Triple("熟年", "2023", "https://p/shunian.jpg")) })
        val h1 = Harness(first)
        assertEquals("https://p/shunian.jpg", h1.repository.poster("5.0 第39集完结 熟年 国产剧", ""))
        assertTrue(first.lastUrl.endsWith("wd=" + URLEncoder.encode("熟年", "UTF-8")))

        val second = FakeFetcher({ cms(Triple("碟中谍6：全面瓦解", "2018", "https://p/mi6.jpg")) })
        val h2 = Harness(second)
        assertEquals("https://p/mi6.jpg", h2.repository.poster("1.0 正片 碟中谍6：全面瓦解（国语版） 动作片", ""))
        assertTrue(second.lastUrl.endsWith("wd=" + URLEncoder.encode("碟中谍6：全面瓦解", "UTF-8")))

        // 挂在标题里的裸集号（`4.0 第24集 …`）同样不进关键词
        val third = FakeFetcher({ cms(Triple("非正式营销", "2024", "https://p/yingxiao.jpg")) })
        val h3 = Harness(third)
        assertEquals("https://p/yingxiao.jpg", h3.repository.poster("4.0 第24集 非正式营销 内地剧", ""))
        assertTrue(third.lastUrl.endsWith("wd=" + URLEncoder.encode("非正式营销", "UTF-8")))
    }

    @Test
    fun 退让到无年份缓存也要核对命中那年() = runBlocking {
        val fetcher = FakeFetcher({ cms(Triple("斗罗大陆", "2018", "https://p/douluo2018.jpg")) })
        val h = Harness(fetcher)
        // 卡片没写年份：认到元数据站唯一那条 2018 版，落库记着它命中的是 2018
        assertEquals("https://p/douluo2018.jpg", h.repository.poster("斗罗大陆电视剧", ""))
        // 卡片写着 2021（年份拼在名字里）：那条 2018 的海报不能退让贴过来，重查也不认
        assertEquals("", h.repository.poster("斗罗大陆2021", ""))
        assertEquals(2, fetcher.calls)
        assertEquals("https://p/douluo2018.jpg", h.repository.cachedPic("斗罗大陆电视剧", ""))
        assertEquals("", h.repository.cachedPic("斗罗大陆2021", ""))
    }

    @Test
    fun 海报源清单由云端覆盖式写入() {
        val store = PosterSourceStore(FakePrefs())
        // 从来没同步过：给一个打包默认地址
        assertEquals(1, store.sources().size)

        val cloud = listOf(
            PosterMetadataSource(id = "poster-a", name = "A站", base = "https://a.example"),
            PosterMetadataSource(id = "poster-b", name = "B站", base = "http://b.example", enabled = false)
        )
        assertEquals(2, store.replaceCatalogSources(cloud))
        assertEquals(2, store.sources().size)
        // 清单里标了 enabled:false 的地址不参与查询（云端临时下线，条目还在）
        assertEquals(listOf("poster-a"), store.enabledSources().map { it.id })

        // 覆盖式写入：下一份清单直接替换，不做增量合并
        assertEquals(1, store.replaceCatalogSources(listOf(cloud[0])))
        assertEquals(listOf("poster-a"), store.sources().map { it.id })

        // 空清单不写：远端没带 posterSources 段时保留上一次同步的结果
        assertEquals(1, store.replaceCatalogSources(emptyList()))
        assertEquals(listOf("poster-a"), store.sources().map { it.id })
    }
}
