package com.afeicn.aiplayer

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * 字符串与布尔的最小 prefs 读写口。抽出来只为让海报的源列表与缓存能被纯 JVM 单测覆盖，
 * 不引 Robolectric（与 [IntPreferences] 同一套路）。
 */
interface StringPreferences {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun flag(key: String, defaultValue: Boolean): Boolean
    fun setFlag(key: String, value: Boolean)
}

private class SharedPreferencesStringPrefs(context: Context, name: String) : StringPreferences {
    private val prefs = context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)
    override fun get(key: String): String? = prefs.getString(key, null)
    override fun put(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
    override fun flag(key: String, defaultValue: Boolean): Boolean = prefs.getBoolean(key, defaultValue)
    override fun setFlag(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }
}

/**
 * 元数据源列表的存储（prefs `poster_sources`）。与播放订阅源分开：播放源要不要能搜、
 * 有没有过 Cloudflare，跟「能不能拿到这张海报」是两件事。
 */
class PosterSourceStore(private val prefs: StringPreferences) {

    constructor(context: Context) : this(SharedPreferencesStringPrefs(context, "poster_sources"))

    /** 总开关：关掉就完全沿用原站图（搜索与列表照常，只是不再向元数据站发请求）。 */
    fun enabled(): Boolean = prefs.flag(KEY_ENABLED, true)

    fun setEnabled(value: Boolean) = prefs.setFlag(KEY_ENABLED, value)

    /** 只有「从来没存过」才种默认地址；用户自己删空的列表保持为空。 */
    fun sources(): List<PosterMetadataSource> {
        val raw = prefs.get(KEY_SOURCES) ?: return PosterSourceRules.defaultSources()
        val list = runCatching { JSONArray(raw) }.getOrNull() ?: return PosterSourceRules.defaultSources()
        return (0 until list.length()).mapNotNull { index ->
            val obj = runCatching { list.optJSONObject(index) }.getOrNull() ?: return@mapNotNull null
            val base = PosterSourceRules.normalizeBase(obj.optString("base"))
            if (base.isEmpty()) return@mapNotNull null
            PosterMetadataSource(
                id = obj.optString("id").ifBlank { base },
                name = obj.optString("name").ifBlank { PosterSourceRules.displayName(base) },
                base = base,
                enabled = obj.optBoolean("enabled", true)
            )
        }
    }

    fun enabledSources(): List<PosterMetadataSource> = sources().filter { it.enabled }

    fun save(list: List<PosterMetadataSource>) {
        val array = JSONArray()
        list.forEach { source ->
            array.put(JSONObject()
                .put("id", source.id)
                .put("name", source.name)
                .put("base", source.base)
                .put("enabled", source.enabled))
        }
        prefs.put(KEY_SOURCES, array.toString())
    }

    /**
     * 加一个地址；同一个站只留一条（按域名去重：填过域名再粘接口地址、或反过来，都不该变成两次请求）。
     * 返回是否真的加了。
     */
    fun add(rawBase: String): Boolean {
        val base = PosterSourceRules.normalizeBase(rawBase)
        if (base.isEmpty()) return false
        val current = sources()
        if (current.any { PosterSourceRules.displayName(it.base) == PosterSourceRules.displayName(base) }) return false
        save(current + PosterMetadataSource(id = base, name = PosterSourceRules.displayName(base), base = base))
        return true
    }

    fun remove(id: String) {
        save(sources().filterNot { it.id == id })
    }

    fun setSourceEnabled(id: String, value: Boolean) {
        save(sources().map { if (it.id == id) it.copy(enabled = value) else it })
    }

    private companion object {
        const val KEY_SOURCES = "sources_v1"
        const val KEY_ENABLED = "enabled_v1"
    }
}

/** 海报缓存的落库读写（prefs `poster_cache`；键、TTL、容量规则都在 [PosterCacheRules]）。 */
class PosterCacheStore(private val prefs: StringPreferences) {

    constructor(context: Context) : this(SharedPreferencesStringPrefs(context, "poster_cache"))

    fun all(): List<PosterCacheEntry> = PosterCacheCodec.decode(prefs.get(KEY_ENTRIES))

    /** 同键覆盖写入，超上限淘汰最旧的。 */
    @Synchronized
    fun put(entry: PosterCacheEntry) {
        if (entry.key.isBlank()) return
        val kept = PosterCacheRules.trim(all().filterNot { it.key == entry.key } + entry)
        prefs.put(KEY_ENTRIES, PosterCacheCodec.encode(kept))
    }

    private companion object {
        const val KEY_ENTRIES = "entries_v1"
    }
}

/** 一次元数据查询的取数动作（默认真实 HTTP，单测里换成假实现）。 */
fun interface PosterTextFetcher {
    fun fetch(url: String, headers: Map<String, String>): String
}

/**
 * 海报元数据查询的编排层：内存 LRU → 落库缓存 → 元数据站（超时 5s、并发 [PosterSourceRules.MAX_IN_FLIGHT]、
 * 同一部剧的并发查询合并成一次）。任何一步失败都只返回空串，界面照常用原站图或占位图。
 */
class PosterMetadataRepository(
    private val sources: PosterSourceStore,
    private val cache: PosterCacheStore,
    private val fetcher: PosterTextFetcher = PosterTextFetcher { url, headers ->
        fetchHttpText(url, headers, PosterSourceRules.TIMEOUT_MS)
    },
    private val clock: () -> Long = System::currentTimeMillis
) {

    /** 热查询的内存层（访问序 LRU，封顶 [MEMORY_LIMIT] 条），让同一部剧在界面上滚上滚下都不碰磁盘。 */
    private val memory = object : LinkedHashMap<String, PosterCacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, PosterCacheEntry>) = size > MEMORY_LIMIT
    }

    /** 同一部剧正在查时后来者等这一次结果，不重复发请求（搜索页并发补图时最容易撞上）。 */
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<PosterCacheEntry?>>()
    private val gate = Semaphore(PosterSourceRules.MAX_IN_FLIGHT)

    /** 这次要不要用元数据源（开关关着或一个地址都没启用就不查）。 */
    fun enabled(): Boolean = sources.enabled() && sources.enabledSources().isNotEmpty()

    /**
     * 只读缓存，不联网：下载记录、最近浏览这类「已经有名字但没有图」的地方用它补图，
     * 零网络也不会有额外流量，没缓存就返回空串交给上层原站图。
     */
    fun cachedPic(title: String, year: String = ""): String {
        val clean = MediaTitle.clean(title)
        val knownYear = year.ifBlank { PosterMatchRules.yearIn(clean) }
        return findCached(PosterCacheRules.lookupKeys(clean, knownYear), clock(), knownYear)?.pic.orEmpty()
    }

    /** 缓存里有没有这部剧（含「查过但没匹配上」的冷却标记）——决定要不要再打一次网络。 */
    private fun findCached(keys: List<String>, now: Long, queryYear: String): PosterCacheEntry? {
        if (keys.isEmpty()) return null
        fun usable(entry: PosterCacheEntry) = fresh(entry, now) && yearFits(queryYear, entry)
        val hit = synchronized(memory) { keys.firstNotNullOfOrNull { memory[it] } }
        if (hit != null && usable(hit)) return hit
        val entry = cache.all().firstNotNullOfOrNull { stored ->
            stored.takeIf { it.key in keys && usable(it) }
        } ?: return null
        synchronized(memory) { memory[entry.key] = entry }
        return entry
    }

    /**
     * 退让到「不带年份」那条缓存时也要核对它命中的年份：同名片不同年是两部作品
     * （`斗罗大陆` 2018 动画版与 2021 真人版），差一年以上就不能互贴。
     */
    private fun yearFits(queryYear: String, entry: PosterCacheEntry): Boolean {
        val gap = PosterCacheRules.yearGap(queryYear, entry.matchedYear)
        return gap == null || gap <= 1
    }

    private fun fresh(entry: PosterCacheEntry, now: Long): Boolean =
        if (entry.miss) PosterCacheRules.missFresh(entry.savedAt, now)
        else PosterCacheRules.hitFresh(entry.savedAt, now)

    /** 一部剧的海报地址；没匹配上或元数据源不可用返回空串。 */
    suspend fun poster(title: String, year: String = ""): String {
        val clean = MediaTitle.clean(title)
        if (clean.isEmpty()) return ""
        // 卡片的年份字段常是空的，年份却拼在名字里（`斗罗大陆2021`）——先捞出来，
        // 缓存键与「差一年以上不算同一部」的判定都用它。
        val knownYear = year.ifBlank { PosterMatchRules.yearIn(clean) }
        val keys = PosterCacheRules.lookupKeys(clean, knownYear)
        if (keys.isEmpty()) return ""
        val now = clock()
        findCached(keys, now, knownYear)?.let { return it.pic }
        if (!enabled()) return ""

        val key = keys.first()
        val waiter = CompletableDeferred<PosterCacheEntry?>()
        val earlier = inFlight.putIfAbsent(key, waiter)
        if (earlier != null) return earlier.await()?.pic.orEmpty()
        val entry = try {
            lookup(clean, knownYear, keys, now).also { waiter.complete(it) }
        } catch (e: Exception) {
            waiter.complete(null)
            null
        } finally {
            inFlight.remove(key)
        }
        return entry?.pic.orEmpty()
    }

    private suspend fun lookup(title: String, year: String, keys: List<String>, now: Long): PosterCacheEntry? =
        gate.withPermit {
            val key = keys.first()
            // 关键词只留剧名主干的第一段：卡片上往往是 `1.0 15集全 三体 国产动漫` 这种源站标题，
            // 原样发过去一条也搜不到；类型词表剥不干净的尾巴（`国产`）靠空格切掉。
            val query = PosterMatchRules.trunk(title).substringBefore(' ').trim()
                .ifBlank { MediaTitle.core(title) }
            if (query.isBlank()) return@withPermit null
            for (source in sources.enabledSources()) {
                val url = PosterSourceRules.searchUrl(source.base, query)
                if (url.isEmpty()) continue
                // 单次硬超时：DNS/连接/读取任一环节卡住都不能把补图协程挂住。
                val body = withTimeoutOrNull(PosterSourceRules.TIMEOUT_MS.toLong()) {
                    withContext(Dispatchers.IO) {
                        runCatching { fetcher.fetch(url, PosterSourceRules.DEFAULT_HEADERS) }.getOrNull()
                    }
                } ?: continue
                val match = PosterMatchRules.pick(title, year, MacCmsParser.parseSearchResponse(body ?: ""))
                    ?: continue
                val entry = entryOf(key, title, year, source, match, now)
                synchronized(memory) { memory[key] = entry }
                cache.put(entry)
                return@withPermit entry
            }
            // 所有启用的元数据源都没匹配上：记一条 miss，1 小时内不再为同一个名字打网络。
            val miss = PosterCacheEntry(key = key, title = title, year = year, pic = "",
                matchedName = "", matchedYear = "", sourceBase = "", savedAt = now, miss = true)
            synchronized(memory) { memory[key] = miss }
            cache.put(miss)
            null
        }

    private fun entryOf(
        key: String,
        title: String,
        year: String,
        source: PosterMetadataSource,
        match: VodItem,
        now: Long
    ): PosterCacheEntry {
        // 备用线路：本次只存不用。整串 vod_play_url 实测 5KB+，按行截断留存，接线路是下一版的事。
        val sample = match.playGroups.firstOrNull()?.lines.orEmpty().take(3)
            .joinToString("\n") { "${it.name}$${it.url}" }
            .take(PosterCacheRules.MAX_PLAY_URL_CHARS)
        return PosterCacheEntry(
            key = key,
            title = title,
            year = year,
            pic = match.vodPic,
            matchedName = match.vodName,
            matchedYear = match.vodYear,
            sourceBase = source.base,
            playFrom = match.playFromLabels.joinToString(","),
            playUrls = sample,
            episodeCount = match.playGroups.maxOfOrNull { it.lines.size } ?: 0,
            savedAt = now
        )
    }

    private companion object {
        const val MEMORY_LIMIT = 200
    }
}
