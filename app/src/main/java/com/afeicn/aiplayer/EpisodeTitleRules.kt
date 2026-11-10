package com.afeicn.aiplayer

/**
 * 下载收尾时的「标题整理」规则层（纯 JVM：只用字符串，不碰 Android 框架与网络，方便单测）。
 *
 * **整理的是哪一层，先说清楚**：离线缓存由 Media3 按**资源 URL** 分片存（`files/downloads` 下，
 * 一集就是几百个分片），磁盘上没有「一集一个文件」可以 `renameTo`；离线播放也是拿原 URL 回查缓存。
 * 所以这里改的是**下载记录里的名字**，并按命名规则算出目标目录名与文件名落到改名台账
 * （[EpisodeRename]）。`id`（SHA-256(url)）与 `url` 全程不动，缓存命中、按 id 删除、
 * `pos:<uri>` 播放进度这三样因此完全不受影响。
 *
 * 命名规则：
 *  - 剧集：`<剧名>/<剧名> 第N集.mp4`
 *  - 电影（一部到底、没有集号）：`<片名>/<片名> (年份).mp4`
 *  - 画质、来源、广告词不进名字（来源仍留在 [OfflineItem.sourceName] 字段里）。
 *
 * 取数顺序：结构化字段（`season` / `episodeNumber` / `totalEpisodes` / `year`）优先，
 * 其次标题里的季与集，最后才是模型兜底（[TidyHint]，只在规则认不出剧名或集号时才用）。
 * 规则和模型都给不出剧名时**不动这条记录**——宁可不改，也不瞎命名。
 */
object EpisodeTitleRules {

    /** 剧名长度上限（超长标题截断；文件名另有字节上限 [MAX_NAME_BYTES]）。 */
    const val MAX_SERIES_CHARS = 40

    /** 文件名字节上限：Android 文件系统单段名 255 字节，留出撞名后缀 ` (2)` 的余量。 */
    const val MAX_NAME_BYTES = 220

    /** 画质 / 播放源 / 广告类前缀（在标题**开头**剥）。 */
    private const val QUALITY_TOKEN =
        """HD\d{3,4}|(?:1080|720|480)[Pp]|4K|2K|BD|TC|TS|(?<![A-Za-z0-9])HD(?![A-Za-z0-9])""" +
            """|蓝光|高清|超清|极致清晰|清晰版|预览|预告片?|正片|完整版|极速秒播|专线播|在线播放|免费观看|无广告|秒播""" +
            """|国语版?|原声|中文字幕|中字|双语"""

    /**
     * 集数进度标记：`全81集` / `81集全` / `更新至24集` / `第24集完结` / `共12集` / `全集` / `完结`，
     * 以及挂在标题里的裸集号 `第21集`（订阅源把集号写进标题字段，剧名主干里不该留着它）。
     */
    private const val PROGRESS_TOKEN =
        """更新至?\s*\d{1,4}\s*集|\d{1,4}\s*集\s*全|第\s*\d{1,4}\s*[集话期]|全\s*\d{1,4}\s*集""" +
            """|共\s*\d{1,4}\s*集|全集|完结|已完结|大结局|连载中|更新中"""

    /** 源站爱挂在标题尾部的类型词（只在结尾剥，且剥完整段至少还剩 2 字，避免吃掉真名）。 */
    private const val GENRE_TOKEN =
        """年代穿越|年代都市|现代都市|都市爱情|都市情感|古装仙侠|古装言情|玄幻仙侠|武侠古装|悬疑推理|悬疑短剧""" +
            """|科幻冒险|家庭伦理|校园青春|警匪动作|恐怖惊悚|抗战谍战|军事战争|综艺娱乐|真人秀""" +
            """|真人剧|短剧|电视剧|连续剧|动画片|动漫|纪录片|网络剧|电影|喜剧|犯罪|惊悚|剧情片|微电影""" +
            // 订阅源按站点自己的分类写地区+体裁（`国产剧`、`国产动漫`…），整剥才不会剩 `国产` 这种半截
            """|国产剧|内地剧|国产动漫|欧美剧|欧美动漫|日本动漫|网络动漫|海外动漫|港台剧|日韩剧|美剧|日剧|韩剧"""

    private val WS = Regex("""\s+""")
    private val EDGE_PUNCT = Regex("""^[\s\-–—_·:：|/、,，.。+\[\]()（）【】]+|[\s\-–—_·:：|/、,，.。+\[\]()（）【】]+$""")

    /** 开头的评分 / 画质前缀。评分要求带小数点或「分」，免得把 `2012` 这种本身就是片名的数字吃掉。 */
    private val LEADING_TOKEN = Regex(
        """^[\s\-–—_·:：|/、,，.。+]*(?:\d{1,3}\.\d(?![\d.])|\d{1,2}\s*分|$QUALITY_TOKEN)""" +
            """[\s\-–—_·:：|/、,，.。+]*"""
    )

    /** 夹在标题各处的画质标记（`蓝光`、`1080P`、`HD`）。 */
    private val QUALITY_ANYWHERE = Regex(QUALITY_TOKEN)

    /** 夹在标题各处的集数进度标记。 */
    private val PROGRESS_ANYWHERE = Regex(PROGRESS_TOKEN)

    /** 结尾的类型词，逐段剥（`…废物太子 年代穿越` → `…废物太子`）。 */
    private val GENRE_SUFFIX = Regex("""[\s\-–—_·:：|/、,，.。+]*(?:$GENRE_TOKEN)$""")

    /** 标题里的集号：`第8集` / `第 08 话`。`更新至8集` 不带「第」，不会被这条误认成集号。 */
    private val TITLE_EPISODE = Regex("""第\s*0*(\d{1,4})\s*[集话期]""")

    /** 标题里的年份：`(2024)` / `（2024）` / 结尾裸 `2024`。 */
    private val TITLE_YEAR = Regex("""[\[\(（【]?\s*((?:19|20)\d{2})\s*[\]\)）】]?\s*$""")

    /** 文件名里的非法字符（Android 只有 `/` 与 NUL 是真禁字，其余按可移植文件名的规矩一起处理）。 */
    private val ILLEGAL_CHARS = Regex("""[/\\:*?"<>|\p{Cntrl}]+""")

    /** 别名分隔：MacCMS 的 `vod_name` 会用 `$` / `|` 把同一部剧的多个名字拼在一起。 */
    private val ALIAS_SPLIT = Regex("""[$|｜]""")

    /**
     * 规则从一条记录里挖出的事实。
     * [complete] 为 false 表示剧名或集号没挖出来 —— 这种条目才需要模型兜底。
     */
    data class Facts(
        val series: String,
        val season: Int?,
        val episode: Int?,
        val year: String,
        val movie: Boolean
    ) {
        val complete: Boolean get() = series.isNotBlank() && (episode != null || movie)
    }

    /** 一条改名计划：改前改后的名字、目录名与文件名、季集号、来源，台账要的全部字段都在里面。 */
    data class RenamePlan(
        val id: String,
        val oldTitle: String,
        val newTitle: String,
        val oldEpisodeName: String,
        val newEpisodeName: String,
        val season: Int,
        val episode: Int,
        val folder: String,
        val oldFileName: String,
        val newFileName: String,
        val aliases: List<String>,
        val sourceName: String,
        val fromAi: Boolean
    )

    /**
     * 一趟整理的结果。
     * [plans] 是名字确实要变的条目；[settledIds] 是已经能定名的条目（含本来就不用改的，调用方据此标记
     * 已整理，下次不再重复审）；[unresolvedIds] 是规则加模型仍认不出名字的条目，**故意不标记**，
     * 等以后模型可用了还能再认一次。
     */
    data class TidyBatch(
        val plans: List<RenamePlan>,
        val settledIds: Set<String>,
        val unresolvedIds: Set<String>
    )

    /** 这条记录需不需要模型兜底（规则认不出剧名或集号）。调用方据此决定要不要花这一次 token。 */
    fun needsModel(item: OfflineItem): Boolean = !facts(item).complete

    /**
     * 按剧名查外部资料（海报、备用线路）时用的关键词：取第一段别名、剥季号与画质 / 集数 / 类型词。
     *
     * 必须先用这套规则剥一遍：订阅源卡片上的名字是 `1.0 15集全 三体 国产动漫` 这种，
     * 原样丢给元数据接口当关键词就一条也搜不到。
     */
    fun seriesKey(rawTitle: String): String {
        val main = aliasSegments(rawTitle).firstOrNull().orEmpty()
        if (main.isBlank()) return ""
        return cleanSeries(EpisodeNaming.splitSeason(main).name)
    }

    /** 标题里标的季号（只看第一段别名，源站垃圾标题也能认出来）。 */
    fun seriesSeason(rawTitle: String): Int? =
        EpisodeNaming.splitSeason(aliasSegments(rawTitle).firstOrNull().orEmpty()).number

    /** 按规则挖剧名、季、集、年份，并判定是不是电影（没有集号且已知集数不超过 1）。 */
    fun facts(item: OfflineItem): Facts {
        val main = aliasSegments(item.title).firstOrNull().orEmpty()
        val seasoned = EpisodeNaming.splitSeason(main)
        val year = item.year.ifBlank { TITLE_YEAR.find(WS.replace(seasoned.name, " ").trim())
            ?.groupValues?.get(1).orEmpty() }
        val season = item.season.takeIf { it > 0 } ?: seasoned.number
        val episode = item.episodeNumber.takeIf { it > 0 }
            ?: item.resolveIndex.takeIf { it > 0 }
            ?: EpisodeNaming.episodeNumber(item.episodeName)
            ?: TITLE_EPISODE.find(WS.replace(seasoned.name, " ").trim())?.groupValues?.get(1)?.toIntOrNull()
        val series = cleanSeries(seasoned.name)
        return Facts(series, season, episode, year, movie = episode == null && item.totalEpisodes <= 1)
    }

    /**
     * 生成一趟改名计划。
     *
     * [hints] 是模型的兜底结果（按原始标题原文匹配），只喂给规则认不出的条目；规则已经挖到的字段
     * 不会被模型覆盖（模型偶尔会把季号改掉）。
     * [takenFileNames] 是本批之外的既有文件名，用来防撞名。
     *
     * 跳过不动的条目：整理过的（`tidiedAt > 0`，含用户撤销回去的名字）、规则和模型都给不出名字的、
     * 本来就已经是这个名字的。
     */
    fun planBatch(
        items: List<OfflineItem>,
        hints: Map<String, TidyHint> = emptyMap(),
        takenFileNames: Set<String> = emptySet()
    ): TidyBatch {
        val plans = mutableListOf<RenamePlan>()
        val settled = mutableSetOf<String>()
        val unresolved = mutableSetOf<String>()
        val taken = takenFileNames.toMutableSet()
        for (item in items) {
            if (item.id.isBlank() || item.tidiedAt > 0L) continue
            val byRules = facts(item)
            val hint = hints[item.title] ?: hints[MediaTitle.clean(item.title)]
            val facts = if (byRules.complete || hint == null) byRules else merge(item, byRules, hint)
            if (!facts.complete) {
                unresolved += item.id
                continue
            }
            settled += item.id
            val newTitle = folderName(facts.series)
            val newEpisodeName = when {
                facts.episode != null -> "第${facts.episode}集"
                facts.movie -> ""
                else -> item.episodeName
            }
            val fileName = uniqueFileName("${fileBase(facts)}.${extensionOf(item)}", taken)
            taken += fileName
            if (newTitle == MediaTitle.clean(item.title) && newEpisodeName == MediaTitle.clean(item.episodeName)) {
                continue
            }
            plans += RenamePlan(
                id = item.id,
                oldTitle = item.title,
                newTitle = newTitle,
                oldEpisodeName = item.episodeName,
                newEpisodeName = newEpisodeName,
                season = facts.season ?: 0,
                episode = facts.episode ?: 0,
                folder = newTitle,
                oldFileName = currentFileName(item),
                newFileName = fileName,
                // 原名字与 `$` 别名段都留着：选集面板的「已下载」角标拿的是源站那串脏标题去比对，
                // 记录里只剩干净剧名的话就再也对不上了（见 OfflineLibrary.sameTitle 的别名分支）。
                aliases = ((listOf(item.title) + aliasSegments(item.title))
                    .map { MediaTitle.clean(it) } + item.aliases)
                    .filter { it.isNotBlank() && it != newTitle }.distinct(),
                sourceName = item.sourceName,
                fromAi = !byRules.complete
            )
        }
        return TidyBatch(plans, settled, unresolved)
    }

    /** 目录名：非法字符换空格、空白归一、按长度截断。 */
    fun folderName(series: String): String = sanitize(series)

    /**
     * 文件名主干（不含扩展名）：
     * `庆余年 第8集` / 有季 `庆余年 S2 第8集` / 电影 `热辣滚烫 (2024)`，电影缺年份就只留片名。
     */
    fun fileBase(facts: Facts): String {
        val series = folderName(facts.series)
        val episode = facts.episode
        return when {
            facts.movie || episode == null ->
                if (facts.year.isBlank()) series else truncateBytes("$series (${facts.year})", MAX_NAME_BYTES)
            facts.season != null && facts.season > 0 -> "$series S${facts.season} 第${episode}集"
            else -> "$series 第${episode}集"
        }
    }

    /** 按记录**现在**的名字算一遍文件名，台账里「改前」那一栏用它，对照才看得出来。 */
    fun currentFileName(item: OfflineItem): String {
        val facts = facts(item).let { it.copy(series = item.title.trim().ifBlank { it.series }) }
        return truncateBytes(fileBase(facts), MAX_NAME_BYTES) + "." + extensionOf(item)
    }

    /** 撞名加后缀：`庆余年 第8集.mp4` → `庆余年 第8集 (2).mp4`（扩展名不参与）。 */
    fun uniqueFileName(name: String, taken: Set<String>): String {
        if (name !in taken) return name
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val extension = if (dot > 0) name.substring(dot) else ""
        var index = 2
        while (index < 1000 && "$stem ($index)$extension" in taken) index++
        return "$stem ($index)$extension"
    }

    /** 扩展名沿用记录里的字段，没有就从 URL 兜一层，再没有按 mp4 记（与 [OfflineItem.toMediaEntry] 同源）。 */
    fun extensionOf(item: OfflineItem): String =
        item.extension.ifBlank {
            item.url.substringBefore('?').substringAfterLast('.', "").lowercase()
        }.ifBlank { "mp4" }

    /** 模型兜底只补规则没挖到的字段，季集号以结构化字段为准。 */
    private fun merge(item: OfflineItem, byRules: Facts, hint: TidyHint): Facts {
        val episode = byRules.episode ?: hint.episode.takeIf { it > 0 }
        return Facts(
            series = byRules.series.ifBlank { cleanSeries(hint.series) },
            season = byRules.season ?: hint.season.takeIf { it > 0 },
            episode = episode,
            year = byRules.year,
            movie = episode == null && item.totalEpisodes <= 1
        )
    }

    /** `A$B|C` → 多个名字，第一段是主名，其余是别名（别名要落库继续参与匹配）。 */
    private fun aliasSegments(raw: String): List<String> =
        ALIAS_SPLIT.split(MediaTitle.clean(raw)).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /**
     * 标题清洗链：去括号注解 → 去集数进度 → 去画质 → 剥开头前缀 → 剥结尾类型词 → 收空白。
     * 季信息已由 [EpisodeNaming.splitSeason] 先剥走，这里不重复处理。
     */
    private fun cleanSeries(raw: String): String {
        var text = WS.replace(MediaTitle.core(raw), " ").trim()
        text = PROGRESS_ANYWHERE.replace(text, " ")
        text = QUALITY_ANYWHERE.replace(text, " ")
        repeat(4) {
            val next = LEADING_TOKEN.replace(text, "")
            if (next == text) return@repeat
            text = next
        }
        repeat(4) {
            val stripped = GENRE_SUFFIX.replace(text, "")
            // 类型词可能就是剧名本身（《短剧》这类），剥完至少得剩两个字。
            if (stripped == text || stripped.trim().length < 2) return@repeat
            text = stripped
        }
        text = TITLE_YEAR.replace(text, " ")
        text = EDGE_PUNCT.replace(text, "")
        text = WS.replace(text, " ").trim()
        return truncateChars(text, MAX_SERIES_CHARS)
    }

    /** 换掉非法字符、收空白、去首尾的点与空白（`..`、结尾 `.` 在文件系统上都会惹麻烦）。 */
    private fun sanitize(raw: String): String {
        var text = WS.replace(ILLEGAL_CHARS.replace(raw, " "), " ").trim()
        text = EDGE_PUNCT.replace(text, "").trim()
        return truncateChars(text, MAX_SERIES_CHARS)
    }

    private fun truncateChars(text: String, limit: Int): String {
        if (text.length <= limit) return text
        return text.substring(0, limit).trimEnd().trimEnd('.', '-', '·')
    }

    /** 按 UTF-8 字节数截断，截在字符边界上（中文名 3 字节一个字，按字符截会顶破 255 字节）。 */
    private fun truncateBytes(text: String, limit: Int): String {
        if (text.toByteArray(Charsets.UTF_8).size <= limit) return text
        val builder = StringBuilder()
        var bytes = 0
        for (symbol in text) {
            val size = symbol.toString().toByteArray(Charsets.UTF_8).size
            if (bytes + size > limit) break
            builder.append(symbol)
            bytes += size
        }
        return builder.toString().trimEnd().trimEnd('.', '-', '·')
    }
}
