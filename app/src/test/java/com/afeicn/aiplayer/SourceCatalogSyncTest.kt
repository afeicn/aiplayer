package com.afeicn.aiplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 清单解析的准入条件：协议、partial 状态、缺字段。
 * 这里盯的是「为什么界面上少了几条源」——协议判定改坏过一次，17 条只进来 14 条。
 */
class SourceCatalogSyncTest {

    private fun catalog(vararg bases: Pair<String, String>): String {
        val entries = bases.joinToString(",") { (id, base) ->
            """{"id":"$id","name":"$id","base":"$base","searchRule":{"kind":"MAC_CMS_API","method":"GET","urlTemplate":"{base}/api.php/provide/vod/?ac=detail&wd={kw}","keywordParam":"wd","resultParser":"json"},"verification":{"status":"verified"}}"""
        }
        return """{"version":2,"updatedAt":"2026-12-30","entries":[$entries]}"""
    }

    @Test
    fun `https 与 http 都收`() {
        val parsed = SourceCatalogSyncManager.parseCatalogEntries(
            catalog("a" to "https://example.com", "b" to "http://plain.example.com")
        )
        assertEquals(listOf("a", "b"), parsed.map { it.id })
    }

    @Test
    fun `非 http 协议与空 base 丢掉`() {
        val parsed = SourceCatalogSyncManager.parseCatalogEntries(
            catalog("a" to "ftp://example.com", "b" to "", "c" to "example.com")
        )
        assertEquals(emptyList<String>(), parsed.map { it.id })
    }

    @Test
    fun `partial 状态的条目不进清单`() {
        val raw = """{"entries":[{"id":"a","name":"a","base":"https://example.com","searchRule":{"kind":"MAC_CMS_API","method":"GET","urlTemplate":"{base}/x?wd={kw}","keywordParam":"wd","resultParser":"json"},"verification":{"status":"partial"}}]}"""
        assertEquals(emptyList<String>(), SourceCatalogSyncManager.parseCatalogEntries(raw).map { it.id })
    }

    @Test
    fun `base 末尾斜杠会被去掉`() {
        val parsed = SourceCatalogSyncManager.parseCatalogEntries(catalog("a" to "https://example.com/"))
        assertEquals("https://example.com", parsed.single().base)
    }

    // ==================== 海报源清单（posterSources 段） ====================

    private fun posterCatalog(vararg items: String) =
        """{"version":3,"entries":[],"posterSources":[${items.joinToString(",")}]}"""

    @Test
    fun `海报源 http 与 https 都收，缺 base 的丢掉`() {
        val parsed = SourceCatalogSyncManager.parsePosterEntries(posterCatalog(
            """{"id":"poster-a","name":"A站","base":"https://a.example"}""",
            """{"id":"poster-b","name":"B站","base":"http://b.example/"}""",
            """{"id":"poster-c","name":"C站","base":"ftp://c.example"}""",
            """{"id":"poster-d","name":"D站"}"""
        ))
        assertEquals(listOf("poster-a", "poster-b"), parsed.map { it.id })
        assertEquals("http://b.example", parsed[1].base)
    }

    @Test
    fun `海报源缺 id 与 name 时用域名补`() {
        val parsed = SourceCatalogSyncManager.parsePosterEntries(
            posterCatalog("""{"base":"https://cj.lziapi.com"}""")
        )
        assertEquals("poster-cj.lziapi.com", parsed.single().id)
        assertEquals("cj.lziapi.com", parsed.single().name)
    }

    @Test
    fun `海报源标了 enabled=false 保留条目`() {
        val parsed = SourceCatalogSyncManager.parsePosterEntries(posterCatalog(
            """{"id":"poster-a","name":"A","base":"https://a.example","enabled":false}"""
        ))
        assertEquals(1, parsed.size)
        assertEquals(false, parsed.single().enabled)
    }

    @Test
    fun `老清单没有 posterSources 段时返回空`() {
        assertEquals(
            emptyList<PosterMetadataSource>(),
            SourceCatalogSyncManager.parsePosterEntries(catalog("a" to "https://example.com"))
        )
    }

    @Test
    fun `打包清单里的海报源段解析得出可用地址`() {
        // 盯的是 assets 那段 JSON 写错：解析不出来就等于海报功能没有云端地址兜底。
        val file = listOf("src/main/assets/source_catalog.json", "app/src/main/assets/source_catalog.json")
            .map { java.io.File(it) }.firstOrNull { it.isFile }
        org.junit.Assume.assumeTrue("单测工作目录里找不到 assets 清单，跳过", file != null)

        val parsed = SourceCatalogSyncManager.parsePosterEntries(file!!.readText())
        assertTrue(parsed.isNotEmpty())
        assertTrue(parsed.all { PosterSourceRules.isValidBase(it.base) })
        assertEquals(parsed.size, parsed.map { it.id }.distinct().size)
    }

    @Test
    fun `内容筛选段解析出六个增删数组`() {
        val raw = """
            {"entries":[],"contentFilter":{
              "categoryAdd":["黑料不打烊"],"categoryRemove":["人妻"],
              "titleAdd":["上门按摩 "],"titleRemove":[],
              "junkAdd":["更多"],"junkRemove":[""]
            }}
        """.trimIndent()
        val rules = SourceCatalogSyncManager.parseContentFilter(raw)
        assertEquals(listOf("黑料不打烊"), rules.categoryAdd)
        assertEquals(listOf("人妻"), rules.categoryRemove)
        assertEquals(listOf("上门按摩"), rules.titleAdd)
        assertTrue(rules.titleRemove.isEmpty())
        assertEquals(listOf("更多"), rules.junkAdd)
        assertTrue(rules.junkRemove.isEmpty())
        assertTrue(!rules.isEmpty)
    }

    @Test
    fun `清单没有内容筛选段时返回空规则`() {
        val rules = SourceCatalogSyncManager.parseContentFilter("""{"entries":[]}""")
        assertTrue(rules.isEmpty)
    }

    @Test
    fun `打包清单里的内容筛选段能解析`() {
        val file = listOf("src/main/assets/source_catalog.json", "app/src/main/assets/source_catalog.json")
            .map { java.io.File(it) }.firstOrNull { it.isFile }
        org.junit.Assume.assumeTrue("单测工作目录里找不到 assets 清单，跳过", file != null)
        val rules = SourceCatalogSyncManager.parseContentFilter(file!!.readText())
        assertTrue("assets 清单里的 contentFilter 段解析不出增删", !rules.isEmpty)
    }

    @Test
    fun `清单地址带时间戳参数以绕开 CDN 缓存`() {
        val url = SourceCatalogSyncManager.catalogUrl(1_700_000_000_000L)
        assertEquals("${SourceCatalogSyncManager.REMOTE_CATALOG_URL}?ts=1700000000000", url)
        assertEquals(url, SourceCatalogSyncManager.catalogUrl(1_700_000_000_000L))
        assertNotEquals(SourceCatalogSyncManager.catalogUrl(1L), SourceCatalogSyncManager.catalogUrl(2L))
    }
}
