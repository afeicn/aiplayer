package com.afeicn.aiplayer

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class SourceCatalogSyncResult(
    val added: Int,
    val updated: Int,
    val total: Int,
    val origin: String,
    val completedAt: Long,
    /** 同步后本机在用的海报源条数（清单没带 `posterSources` 段时保持原样）。 */
    val posterTotal: Int = 0
)

/** Keeps the verified source list in sync from GitHub, with the packaged catalog as an offline fallback. */
class SourceCatalogSyncManager(
    context: Context,
    private val sourceStore: OnlineSourceStore,
    private val posterSourceStore: PosterSourceStore,
    private val contentFilterStore: ContentFilterStore
) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("source_catalog_sync", Context.MODE_PRIVATE)

    fun autoSyncEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_SYNC, true)

    fun setAutoSyncEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_SYNC, enabled).apply()
    }

    fun lastSyncAt(): Long = prefs.getLong(KEY_LAST_SYNC_AT, 0L)

    fun bundledEntryCount(): Int = runCatching {
        appContext.assets.open(ASSET_NAME).bufferedReader().use { parseCatalogEntries(it.readText()).size }
    }.getOrDefault(0)

    /** Auto-sync once per day while the app is opened. Manual sync always checks the remote catalog. */
    fun syncIfDue(scope: CoroutineScope) {
        if (!autoSyncEnabled()) return
        val now = System.currentTimeMillis()
        val lastAttempt = prefs.getLong(KEY_LAST_ATTEMPT_AT, 0L)
        if (now - lastAttempt < AUTO_SYNC_INTERVAL_MS) return
        prefs.edit().putLong(KEY_LAST_ATTEMPT_AT, now).apply()
        scope.launch { runCatching { syncNow() } }
    }

    suspend fun syncNow(): SourceCatalogSyncResult = withContext(Dispatchers.IO) {
        val downloaded = runCatching { fetchRemoteCatalog() }.getOrNull()
        val remote = downloaded?.let { runCatching { parseCatalogEntries(it) }.getOrNull() }?.takeIf { it.isNotEmpty() }
        // 海报源跟订阅源读同一份清单文本：远端能用就都用远端，否则都退回内置清单，
        // 不出现「订阅源是新的、海报源还是旧的」这种混着的状态。
        val (catalog, rawUsed, origin) = if (remote != null) {
            Triple(remote, downloaded!!, "远端清单")
        } else {
            val bundled = appContext.assets.open(ASSET_NAME).bufferedReader().use { it.readText() }
            Triple(parseCatalogEntries(bundled), bundled, "内置清单")
        }
        require(catalog.isNotEmpty()) { "成功源清单为空" }
        val posters = runCatching { parsePosterEntries(rawUsed) }.getOrDefault(emptyList())
        // 内容筛选词表的增删也走这一份清单：线上误杀一部正片，改清单就能撤词，不用发版。
        // 清单里没有 contentFilter 段时不动本机词表（多半是清单回滚，不是要撤保护）。
        val filterRules = runCatching { parseContentFilter(rawUsed) }.getOrNull()
        if (filterRules != null && !filterRules.isEmpty) {
            contentFilterStore.save(filterRules)
            ContentFilter.configure(filterRules)
        }

        val merged = sourceStore.mergeCatalogSources(catalog)
        val posterTotal = posterSourceStore.replaceCatalogSources(posters)
        val completedAt = System.currentTimeMillis()
        prefs.edit()
            .putLong(KEY_LAST_SYNC_AT, completedAt)
            .putLong(KEY_LAST_ATTEMPT_AT, completedAt)
            .putInt(KEY_LAST_ADDED, merged.first)
            .putInt(KEY_LAST_UPDATED, merged.second)
            .putInt(KEY_LAST_POSTERS, posterTotal)
            .putString(KEY_LAST_ORIGIN, origin)
            .apply()
        SourceCatalogSyncResult(
            added = merged.first,
            updated = merged.second,
            total = catalog.size,
            origin = origin,
            completedAt = completedAt,
            posterTotal = posterTotal
        )
    }

    private fun fetchRemoteCatalog(): String {
        val connection = URL(catalogUrl(System.currentTimeMillis())).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 8_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "AIPlayer-SourceCatalog/1")
            val status = connection.responseCode
            check(status in 200..299) { "远端清单 HTTP $status" }
            return connection.inputStream.bufferedReader().use { reader ->
                val content = reader.readText()
                require(content.length <= MAX_CATALOG_CHARS) { "远端清单过大" }
                content
            }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        /**
         * 清单解析：放在 companion 里标 internal，单测不用造 Context 也能直接跑。
         *
         * base 接受 http 与 https：App 其余入口（手动加源、下载、海报源）本来就两种都认，
         * Manifest 也开了 usesCleartextTraffic。以前这里只收 https，会把只有明文地址的站点整条丢掉。
         */
        internal fun parseCatalogEntries(raw: String): List<OnlineVideoSource> {
            val items = JSONObject(raw).optJSONArray("entries") ?: JSONArray()
            return buildList {
                for (index in 0 until items.length()) {
                    val item = items.optJSONObject(index) ?: continue
                    val verificationStatus = item.optJSONObject("verification")?.optString("status").orEmpty()
                    if (verificationStatus.equals("partial", ignoreCase = true)) continue
                    val id = item.optString("id").trim()
                    val name = item.optString("name").trim()
                    val base = item.optString("base").trim().trimEnd('/')
                    val schemeAllowed = base.startsWith("http://", ignoreCase = true) ||
                        base.startsWith("https://", ignoreCase = true)
                    if (id.isBlank() || name.isBlank() || !schemeAllowed) continue
                    val ruleJson = item.optJSONObject("searchRule")?.toString()
                        ?: item.optString("searchRule").takeIf { it.startsWith("{") }
                    val rule = SearchRule.fromJson(ruleJson)
                    if (rule == null) continue
                    add(
                        OnlineVideoSource(
                            id = id,
                            name = name,
                            base = base,
                            referer = item.optString("referer"),
                            userAgent = item.optString("userAgent"),
                            enabled = item.optBoolean("enabled", true),
                            type = SourceType.VIDEO,
                            searchRule = rule
                        )
                    )
                }
            }
        }


        /**
         * 海报源清单（`posterSources` 段）：地址同样收 http 与 https，缺地址的丢掉。
         * 老清单没有这一段时返回空列表，由 [PosterSourceStore.replaceCatalogSources] 保留上一次的结果。
         */
        internal fun parsePosterEntries(raw: String): List<PosterMetadataSource> {
            val items = JSONObject(raw).optJSONArray("posterSources") ?: JSONArray()
            return buildList {
                for (index in 0 until items.length()) {
                    val item = items.optJSONObject(index) ?: continue
                    val base = PosterSourceRules.normalizeBase(item.optString("base"))
                    if (base.isEmpty()) continue
                    val host = PosterSourceRules.displayName(base)
                    add(
                        PosterMetadataSource(
                            id = item.optString("id").trim().ifBlank { "poster-$host" },
                            name = item.optString("name").trim().ifBlank { host },
                            base = base,
                            // 清单里写 "enabled": false 就是云端临时下线这个地址（条目保留、不参与查询），
                            // 比直接从清单里删掉更好回滚。
                            enabled = item.optBoolean("enabled", true)
                        )
                    )
                }
            }
        }

        /**
         * 内容筛选词表的增删（`contentFilter` 段）。六个数组都可以缺，缺的就是空。
         * 没有这一段时返回空规则，调用方据此保留本机词表。
         */
        internal fun parseContentFilter(raw: String): ContentFilterRules {
            val obj = JSONObject(raw).optJSONObject("contentFilter") ?: return ContentFilterRules()
            fun arr(key: String): List<String> {
                val items = obj.optJSONArray(key) ?: return emptyList()
                return buildList {
                    for (i in 0 until items.length()) add(items.optString(i).trim())
                }.filter { it.isNotEmpty() }
            }
            return ContentFilterRules(
                categoryAdd = arr("categoryAdd"),
                categoryRemove = arr("categoryRemove"),
                titleAdd = arr("titleAdd"),
                titleRemove = arr("titleRemove"),
                junkAdd = arr("junkAdd"),
                junkRemove = arr("junkRemove")
            )
        }

        /**
         * 清单地址加一个时间戳参数：raw.githubusercontent.com 的 edge 缓存 max-age=300，
         * 移动网络出口常常命中旧副本，表现为「刚推的新源同步不到」。带参数后每次都是新 URL。
         */
        internal fun catalogUrl(timestamp: Long): String = "$REMOTE_CATALOG_URL?ts=$timestamp"

        const val REMOTE_CATALOG_URL =
            "https://raw.githubusercontent.com/afeicn/aiplayer/main/app/src/main/assets/source_catalog.json"
        private const val ASSET_NAME = "source_catalog.json"
        private const val MAX_CATALOG_CHARS = 512_000
        private const val AUTO_SYNC_INTERVAL_MS = 24L * 60L * 60L * 1000L
        private const val KEY_AUTO_SYNC = "auto_sync_enabled"
        private const val KEY_LAST_SYNC_AT = "last_sync_at"
        private const val KEY_LAST_ATTEMPT_AT = "last_attempt_at"
        private const val KEY_LAST_ADDED = "last_added"
        private const val KEY_LAST_UPDATED = "last_updated"
        private const val KEY_LAST_POSTERS = "last_posters"
        private const val KEY_LAST_ORIGIN = "last_origin"
    }
}
