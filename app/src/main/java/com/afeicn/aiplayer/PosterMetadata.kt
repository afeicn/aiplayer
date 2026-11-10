package com.afeicn.aiplayer

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 海报元数据源：专门「按剧名查海报」的地址，跟播放用的订阅源分开配。
 *
 * 为什么分开：播放源大多是站点自己的搜索页（HTML、常带 Cloudflare），列表页基本不给图；
 * MacCMS 类 JSON 接口（`{base}/api.php/provide/vod/?ac=detail&wd=剧名`）却稳定给 `vod_pic`。
 * 所以海报统一向这类接口要，原站图退成兜底。
 */
data class PosterMetadataSource(
    val id: String,
    val name: String,
    val base: String,
    val enabled: Boolean = true
)

/** 元数据地址的规范化与 URL 拼法（纯 JVM，可单测）。 */
object PosterSourceRules {

    /** 实测可用的默认元数据地址（海报直链、无需 referer）。 */
    const val DEFAULT_BASE = "https://cj.lziapi.com"

    /** 单次查询超时：补图是异步的，5 秒拿不到就当失败，不能拖住界面。 */
    const val TIMEOUT_MS = 5_000

    /** 同时只允许几个元数据请求在飞。界面是滚到哪儿补到哪儿，这里兜住同时打站的条数。 */
    const val MAX_IN_FLIGHT = 2

    /** 部分站点会挡无 UA 的直连，这里用普通浏览器 UA（海报图片本身由 Coil 带 UA 加载）。 */
    val DEFAULT_HEADERS: Map<String, String> = mapOf("User-Agent" to
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36")

    /**
     * 规范化用户填的地址：去掉查询串与末尾斜杠。
     * 填域名（`https://a.com`）和直接把接口地址粘进来（`https://a.com/api.php/provide/vod/?ac=detail&wd=x`）都能用。
     */
    fun normalizeBase(raw: String): String {
        val text = raw.trim().substringBefore('#').substringBefore('?').trimEnd('/')
        return if (text.startsWith("http://", true) || text.startsWith("https://", true)) text else ""
    }

    /** 是不是一个能用的地址（空或不是 http(s) 都不算）。 */
    fun isValidBase(raw: String): Boolean = normalizeBase(raw).isNotEmpty()

    /** 按剧名查详情的 URL。填进来的已经是接口路径就不再叠一层。 */
    fun searchUrl(base: String, keyword: String): String {
        val normalized = normalizeBase(base)
        if (normalized.isEmpty() || keyword.isBlank()) return ""
        val endpoint = if (normalized.contains("provide/vod")) normalized else "$normalized/api.php/provide/vod"
        return "$endpoint/?ac=detail&wd=${URLEncoder.encode(keyword.trim(), "UTF-8")}"
    }

    /** 源名：设置页显示用，取主机名，够认就行。 */
    fun displayName(base: String): String =
        normalizeBase(base).substringAfter("//").substringBefore('/').substringBefore(':')

    fun defaultSources(): List<PosterMetadataSource> =
        listOf(PosterMetadataSource(id = "default-lziapi", name = displayName(DEFAULT_BASE), base = DEFAULT_BASE))
}

/**
 * 缓存条目：一部剧的海报，以及元数据站顺带给的备用线路信息。
 *
 * [miss] 为 true 表示「查过但没匹配上」，这种结果只短期有效（[PosterCacheRules.MISS_TTL_MS]），
 * 免得每次搜索都重打一遍同一个搜不到的名字。
 */
data class PosterCacheEntry(
    val key: String,
    val title: String,
    val year: String,
    val pic: String,
    val matchedName: String,
    val matchedYear: String,
    val sourceBase: String,
    val playFrom: String = "",
    val playUrls: String = "",
    val episodeCount: Int = 0,
    val savedAt: Long = 0L,
    val miss: Boolean = false
)

/** 缓存键、TTL 与容量（纯 JVM，可单测）。 */
object PosterCacheRules {

    /** 命中结果长期有效：海报 URL 几年不换，过期了才再联网核对一次。 */
    const val HIT_TTL_MS = 90L * 24 * 60 * 60 * 1000

    /** 没匹配上的结果只留 1 小时，之后允许再试（源站可能补了条目）。 */
    const val MISS_TTL_MS = 60 * 60 * 1000L

    /** 落库条目上限：超出按保存时间淘汰最旧的（prefs 里塞太多长串会拖慢启动）。 */
    const val MAX_ENTRIES = 200

    /** 备用线路地址只留这么长：一部剧的 `vod_play_url` 实测有 5KB+，全存会把 prefs 撑爆。 */
    const val MAX_PLAY_URL_CHARS = 512

    /** 键：归一化剧名 + 年份。年份缺失用空串，读的时候按「同年 → 差一年内 → 无年份」依次退让。 */
    fun cacheKey(name: String, year: String): String {
        val core = PosterMatchRules.matchKey(name)
        return if (core.isEmpty()) "" else "$core|${fourDigit(year)}"
    }

    /** 一部剧可以接受哪些缓存键，按可信度排序。 */
    fun lookupKeys(name: String, year: String): List<String> {
        val core = PosterMatchRules.matchKey(name)
        if (core.isEmpty()) return emptyList()
        val known = fourDigit(year)
        val keys = mutableListOf("$core|$known")
        if (known.isNotEmpty()) {
            val yearValue = known.toIntOrNull()
            if (yearValue != null) keys += listOf("$core|${yearValue + 1}", "$core|${yearValue - 1}")
        }
        keys += "$core|"
        return keys.distinct()
    }

    /** 年份差：任何一边没有四位年份就返回 null（不参与判定）。 */
    fun yearGap(a: String, b: String): Int? {
        val left = fourDigit(a).toIntOrNull() ?: return null
        val right = fourDigit(b).toIntOrNull() ?: return null
        return kotlin.math.abs(left - right)
    }

    /** 命中条目还新鲜吗。 */
    fun hitFresh(savedAt: Long, now: Long): Boolean = now - savedAt in 0 until HIT_TTL_MS

    /** 未命中条目还在冷却期内吗（期内不再联网）。 */
    fun missFresh(savedAt: Long, now: Long): Boolean = now - savedAt in 0 until MISS_TTL_MS

    /** 落库前淘汰最旧的，保留 [MAX_ENTRIES] 条。 */
    fun trim(entries: List<PosterCacheEntry>, max: Int = MAX_ENTRIES): List<PosterCacheEntry> =
        if (entries.size <= max) entries else entries.sortedByDescending { it.savedAt }.take(max)

    private fun fourDigit(raw: String): String =
        Regex("""(?:19|20)\d{2}""").find(raw.trim())?.value.orEmpty()
}

/**
 * 从元数据站返回的一堆候选里挑「就是这部」的那条。
 *
 * 这类接口的 `wd=` 是模糊匹配，实测「我不是大师」返回 2000 条、前三名里两条毫不相干
 * （`四万万人民`、`海灯传奇`），所以匹配只能保守：
 *  1. 名字先归一到主干（剥别名段 / 季号 / 画质 / 集数 / 已知类型词 / 结尾拼的年份），
 *     然后**只允许两种相等**：完全相等，或只差「空格后面的标签段」（`三体 国产` ↔ `三体`）。
 *     不做任何包含式放宽——`暗刃觉醒` 与 `暗刃` 中间没有空格，仍然算两部片；
 *     多出来的那段是 `重制版`、`剧场版` 这类版本标记时也不算标签；
 *  2. 解说 / 预告 / 花絮这类衍生条目不与正片匹配（`庆余年[电影解说]` 直接排除）；
 *  3. 两边都有年份时，相差超过 1 年不采用；
 *  4. 查询带了季号而候选是另一季，不采用（`庆余年 第二季` 不能贴第一季的图）。
 * 认不准就不贴，让它退回原站图或占位图。
 */
object PosterMatchRules {

    /** 衍生 / 二次创作条目：源站会把它们和正片混在同一个搜索结果里。 */
    private val NOISE = listOf(
        "电影解说", "影视解说", "深度解说", "解说", "预告", "先行预告", "片花", "花絮", "幕后",
        "特辑", "删减", "片段", "切片", "混剪", "剪辑", "彩蛋", "访谈", "发布会", "盛典", "晚会",
        "直播", "宣传片", "一口气看完", "深度解析", "看片报告"
    )

    /** 名字结尾的年份：`三体2023` 这类把年份拼进片名的写法。 */
    private val TRAILING_YEAR = Regex("""[\s\-–—_·]*(?:19|20)\d{2}\s*$""")
    private val WS = Regex("""\s+""")

    /**
     * 比对主干：按 [EpisodeTitleRules.seriesKey] 剥别名段 / 季号 / 画质 / 集数 / 已知类型词，
     * 再剥结尾拼的年份，**空格保留**——空格正是站点挂标签的分隔符。
     */
    fun trunk(name: String): String =
        TRAILING_YEAR.replace(EpisodeTitleRules.seriesKey(name), "").trim()

    /** 缓存与去重用的键：主干第一段归一化（站点挂在后面的标签段不参与键）。 */
    fun matchKey(name: String): String = MediaTitle.normalize(trunk(name).substringBefore(' '))

    /** 版本变体标记：多出来的那一段要是这些词，那是另一部片子，不是站点挂的类型标签。 */
    private val VARIANT = listOf(
        "重制", "重播", "修复", "剧场版", "番外", "特别版", "特别篇", "导演剪辑", "加长",
        "精选", "合集", "前传", "后传", "续篇", "删减版"
    )

    /**
     * 两边主干只差在「空格后面的标签段」时返回段数，否则 null。
     *
     * 类型词表不可能穷举（`国产动漫`、`女频恋爱` 这类说法源站想怎么写就怎么写），但站点挂标签
     * 一律用空格分隔，所以按空格边界比：`三体 国产` 与 `三体` 算同一部；
     * `暗刃觉醒` 与 `暗刃` 中间没有空格，仍然算两部片。段数与段长都设上限，免得把副标题当标签；
     * 段里带「重制版 / 剧场版」这类版本标记的也不算标签（`凡人修仙传 重制版` 不是 `凡人修仙传`）。
     */
    private fun tagSegments(query: String, candidate: String): Int? {
        val (short, long) = if (query.length <= candidate.length) query to candidate else candidate to query
        if (short.length < 2 || !long.startsWith(short) || long.getOrNull(short.length)?.isWhitespace() != true) return null
        val parts = WS.split(long.substring(short.length).trim())
        if (parts.size !in 1..2) return null
        if (parts.any { part -> part.length !in 1..8 || VARIANT.any { part.contains(it) } }) return null
        return parts.size
    }

    /**
     * 名字里拼着的四位年份（`斗罗大陆2021`）。订阅源常把年份写进标题而不是单独字段，
     * 年份判定要先把它捞出来，否则同名不同年的片子（2018 动画版 / 2021 真人版）会互贴海报。
     */
    fun yearIn(name: String): String = Regex("""(?:19|20)\d{2}""").find(name)?.value.orEmpty()

    /** 候选名字里是不是解说 / 预告这类衍生内容。 */
    fun isNoise(name: String): Boolean {
        val text = MediaTitle.normalize(name)
        return NOISE.any { text.contains(MediaTitle.normalize(it)) }
    }

    /** 候选条目带的季号（`庆余年第二季` → 2；没有返回 null）。 */
    fun seasonOf(name: String): Int? = EpisodeTitleRules.seriesSeason(name)

    /**
     * 挑一条。[queryName] 是界面上那张卡的片名（可以是源站那串脏标题），[queryYear] 是它的年份（可空）。
     * 返回 null 表示「没有可信的匹配」，调用方保持原图。
     */
    fun pick(queryName: String, queryYear: String, candidates: List<VodItem>): VodItem? {
        val queryTrunk = trunk(queryName)
        if (queryTrunk.isEmpty() || candidates.isEmpty()) return null
        val queryFlat = MediaTitle.normalize(queryTrunk)
        val querySeason = seasonOf(queryName)
        // 字段里没有年份就用名字里拼的那年（`斗罗大陆2021`），两边都这么算，年份判定才不会形同虚设
        val leftYear = queryYear.ifBlank { yearIn(queryName) }
        return candidates.mapNotNull { candidate ->
            val name = candidate.vodName.trim()
            if (name.isEmpty() || candidate.vodPic.isBlank() || isNoise(name)) return@mapNotNull null
            val candidateTrunk = trunk(name)
            if (candidateTrunk.isEmpty()) return@mapNotNull null
            // 归一化后完全相等最可信；只差空格标签段的算次一档；其余一律不算同一部。
            val shape = when {
                MediaTitle.normalize(candidateTrunk) == queryFlat -> 0
                tagSegments(queryTrunk, candidateTrunk) != null -> 1
                else -> return@mapNotNull null
            }
            val gap = PosterCacheRules.yearGap(leftYear, candidate.vodYear.ifBlank { yearIn(name) })
            if (gap != null && gap > 1) return@mapNotNull null
            val candidateSeason = seasonOf(name)
            if (querySeason != null && candidateSeason != null && candidateSeason != querySeason) return@mapNotNull null
            // 排序：先比年份远近（同名翻拍最容易贴错，年份近的那条才是），再比名字形状，最后偏向更短的名字。
            Triple(gap ?: 0, shape, name.length) to candidate
        }.sortedWith(compareBy({ it.first.first }, { it.first.second }, { it.first.third }))
            .firstOrNull()?.second
    }
}

/** 缓存条目的 JSON 编解码（纯 JVM，可单测）。 */
object PosterCacheCodec {

    fun encodeEntry(entry: PosterCacheEntry): String = JSONObject().apply {
        put("key", entry.key)
        put("title", entry.title)
        put("year", entry.year)
        put("pic", entry.pic)
        put("matched", entry.matchedName)
        put("matched_year", entry.matchedYear)
        put("base", entry.sourceBase)
        put("from", entry.playFrom)
        put("urls", entry.playUrls)
        put("count", entry.episodeCount)
        put("at", entry.savedAt)
        put("miss", entry.miss)
    }.toString()

    /** 单条坏了返回 null（丢这一条，不牵连整张表）。 */
    fun decodeEntry(raw: String): PosterCacheEntry? {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val key = obj.optString("key").trim()
        if (key.isEmpty()) return null
        return PosterCacheEntry(
            key = key,
            title = obj.optString("title").trim(),
            year = obj.optString("year").trim(),
            pic = obj.optString("pic").trim(),
            matchedName = obj.optString("matched").trim(),
            matchedYear = obj.optString("matched_year").trim(),
            sourceBase = obj.optString("base").trim(),
            playFrom = obj.optString("from").trim(),
            playUrls = obj.optString("urls").trim(),
            episodeCount = obj.optInt("count"),
            savedAt = obj.optLong("at"),
            miss = obj.optBoolean("miss")
        )
    }

    fun encode(entries: List<PosterCacheEntry>): String =
        JSONArray().apply { entries.forEach { put(encodeEntry(it)) } }.toString()

    /** 整段坏了返回空表（缓存读不回来就当没有，重新联网补）。 */
    fun decode(raw: String?): List<PosterCacheEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index -> decodeEntry(array.optString(index)) }
            .filter { it.pic.isNotBlank() || it.miss }
    }
}
