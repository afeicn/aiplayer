package com.afeicn.aiplayer

import org.junit.Assert.assertEquals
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
}
