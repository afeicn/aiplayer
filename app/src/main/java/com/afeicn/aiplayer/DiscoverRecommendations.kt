package com.afeicn.aiplayer

/**
 * 发现页「还没输入关键词」时的推荐内容。
 *
 * 分两层，来源不同，别混为一谈：
 * ① [HotSearchCatalog] 热门搜索榜——内置精选关键词，不依赖网络、不依赖订阅源，点了就发起真搜索；
 * ② [RecommendationSeeds] 推荐流种子池——另一批片名，真跑一次跨源搜索再聚合成 [RecommendationRules] 的卡片，
 *    卡片上的封面、年份、「N 个源」全部来自真实结果，没有启用中的源时这一层为空，由 UI 显示引导。
 * 两层的词刻意分开：同一批词做两件事，「为你推荐」就只是把热搜那 6 条又渲染一遍。
 */

/** 内置热搜榜。影视/动漫向，与 App 只做视频的范围一致。 */
object HotSearchCatalog {

    /**
     * 榜单关键词，按热度序（榜单第 1 名在前）。
     *
     * 2026-12-30 换的当期榜单：猫眼全网热度榜、骨朵热度指数日榜、云合全端热度、
     * 豆瓣实时热门电视、爱奇艺风云榜、优酷热度榜、腾讯热搜榜、芒果热搜榜交叉出来的
     * 前 6 条（每条至少在 5 个榜上），并且逐条拿清单里的订阅源搜过——6 条全部命中。
     * 换榜时保持这个口径：先过榜单交叉，再过订阅源，别把源上搜不到的热剧放上来。
     */
    val keywords: List<String> = listOf(
        "美顺与长生", "紫色大丽花", "心诉", "新聊斋", "云初令", "明日乐园"
    )

    /** 榜单展示条数（两列三行）。 */
    const val DISPLAY_COUNT = 6

    fun display(): List<String> = keywords.take(DISPLAY_COUNT)
}

/**
 * 推荐流的种子池：每次预取从这里随机抽几条去真搜。
 *
 * 刻意不跟 [HotSearchCatalog.keywords] 共用词表——共用时「为你推荐」出来的就是热搜那 6 条本身，
 * 推荐层没有提供任何新信息。池子取当期榜单第 7 名往后的片名，外加动漫（完美世界、仙逆），
 * 与热搜 6 条零重叠（DiscoverRecommendationsTest 里钉住这条约束）。
 *
 * 换池子保持 T-0042 的口径：先过榜单交叉，再拿清单里的订阅源逐条搜过，只留真的搜得到的
 * （2026-12-30 这 12 条全部 ≥6/17 个源命中）。别把源上召回不到的热剧放进来，
 * 那种词只会让推荐流整段拉空，然后落进 30 分钟的拉空冷却。
 */
object RecommendationSeeds {

    val pool: List<String> = listOf(
        "此刻的生活", "隐瞒之事", "广州风云", "士兵荣耀", "两京十五日", "古乐风华录",
        "大王别慌张2", "风生水起", "小城良方", "兰香如故", "完美世界", "仙逆"
    )

    /** 单次预取的条数：再多会拖慢发现页首屏、给订阅源加压。 */
    const val PICK_COUNT = 3

    /** 随机抽取，避免每台设备每次启动都打同一组词（固定词组是站点风控最容易认的指纹）。 */
    fun prefetch(random: kotlin.random.Random = kotlin.random.Random): List<String> =
        pool.shuffled(random).take(PICK_COUNT)

    /**
     * 种子池指纹。缓存落盘时记下它，读盘时比对：换池子（或改了条数）后旧缓存直接作废，
     * 不用等 [RecommendationRules.CACHE_TTL_MS] 到点——换榜当天手机上还显示上个池子的片名，
     * 就是缺这一步。
     */
    fun fingerprint(): String = pool.joinToString("|")
}

object RecommendationRules {

    /** 推荐流卡片上限。 */
    const val MAX_CARDS = 8

    /** 没有启用中的源就不去白跑网络，UI 改显示引导。 */
    fun shouldPrefetch(enabledSources: Int): Boolean = enabledSources > 0

    /** 推荐流缓存有效期：一天开几次 App 也只真实搜索一次（默认 12 小时）。 */
    const val CACHE_TTL_MS = 12L * 60L * 60L * 1000L

    /** 上次预取一条都没召回时的重试冷却（默认 30 分钟）。 */
    const val EMPTY_COOLDOWN_MS = 30L * 60L * 1000L

    /** 缓存是否还在有效期内（[savedAt] = 0 表示从没存过）。 */
    fun cacheFresh(savedAt: Long, now: Long, ttl: Long = CACHE_TTL_MS): Boolean =
        savedAt > 0 && now >= savedAt && now - savedAt < ttl

    /**
     * 缓存是不是当前这批种子取来的。[savedStamp] 为 null 表示老版本落盘时没记指纹，
     * 一律当作失配作废：种子池换掉之后还端旧卡片给用户，等于换了榜单却没换推荐。
     */
    fun cacheMatchesSeeds(savedStamp: String?, seedStamp: String): Boolean = savedStamp == seedStamp

    /** 上次预取是拉空（[lastCount] = 0）且还没过冷却期：不要再打源，等冷却结束。 */
    fun inEmptyCooldown(
        lastAttemptAt: Long,
        lastCount: Int,
        now: Long,
        cooldown: Long = EMPTY_COOLDOWN_MS
    ): Boolean = lastAttemptAt > 0 && lastCount == 0 && now >= lastAttemptAt && now - lastAttemptAt < cooldown

    /**
     * 单个种子最多贡献几张卡。搜「仙逆」这类词，源站会把正片、剧场版、番外一起吐回来，
     * 不设上限时整屏推荐全是同一个 IP（2026-12-30 真机上 6 张里 4 张是仙逆）。
     */
    const val MAX_PER_SEED = 3

    /**
     * 把多个关键词各自的聚合结果合成一条推荐流。
     *
     * 不同关键词可能命中同一部剧（如「三体」与「三体 第二季」各自命中同名结果），
     * 这里摊平 hit 后交给 [VodAggregator] 重新按同名合并，源数才不会重复计数。
     * 排序上把「有封面」排在前面——推荐流里全是占位图等于没推荐。
     * 排完再按种子配额筛一遍（[MAX_PER_SEED]）：名额宁可空着，也不让一个 IP 占满整屏。
     */
    fun merge(
        groups: List<List<AggregatedVod>>,
        limit: Int = MAX_CARDS,
        maxPerSeed: Int = MAX_PER_SEED
    ): List<AggregatedVod> {
        val hits = groups.flatMap { card -> card.flatMap { it.hits } }
        if (hits.isEmpty()) return emptyList()
        val ranked = VodAggregator.aggregate(hits)
            .filter { it.name.isNotBlank() }
            .sortedWith(
                compareByDescending<AggregatedVod> { it.pic.isNotBlank() }
                    .thenByDescending { it.sourceCount }
                    .thenByDescending { it.year.toIntOrNull() ?: 0 }
                    .thenBy { it.name }
            )
        // 卡片属于哪个种子：groups 的每个内层列表就是那个关键词自己的聚合结果，按片名回查。
        // 同名被两个关键词同时命中时算第一个种子，只影响配额，不影响卡片内容。
        val seedOf = HashMap<String, Int>()
        groups.forEachIndexed { index, cards ->
            cards.forEach { card -> seedOf.putIfAbsent(card.name, index) }
        }
        // 站点常把同一部剧标成「此刻的生活」和「此刻的生活[全集]」两张卡：按剥掉画质/完结注解后的
        // 核心名再去一次重，保留排序更靠前的那张（源更多、年份更新的那个）。季名不剥，
        // 「庆余年[第一季]」与「庆余年[第二季]」仍是两张卡。
        val seenCore = HashSet<String>()
        val distinct = ranked.filter { card -> seenCore.add(MediaTitle.progressCore(card.name)) }
        val takenPerSeed = HashMap<Int, Int>()
        return distinct.filter { card ->
            val seed = seedOf[card.name] ?: return@filter true
            val taken = takenPerSeed.getOrDefault(seed, 0)
            if (taken >= maxPerSeed) false
            else {
                takenPerSeed[seed] = taken + 1
                true
            }
        }.take(limit)
    }

    /**
     * 搜索落空时的本地匹配：在已加载的推荐流里找这部剧。
     * 推荐流本身就是短关键词真实跨源搜索的聚合结果，卡片带真封面、详情页地址与来源信息，
     * 命中就能直接当搜索结果用，零网络请求——「斗罗大陆剧场版 剑道尘心」这类全名
     * 在源站搜不到，但推荐里往往就有。
     * 先按同名（剥「[第一季全]」等标记、忽略空白）；不中就要求关键词的每个空格分段
     * （长度 ≥2）都出现在卡片标题里。
     */
    fun matchByTitle(recommendations: List<AggregatedVod>, keyword: String): List<AggregatedVod> {
        val kw = MediaTitle.clean(keyword)
        if (kw.isBlank() || recommendations.isEmpty()) return emptyList()
        val exact = recommendations.filter { OfflineLibrary.sameTitle(it.name, kw) }
        if (exact.isNotEmpty()) return exact
        val tokens = kw.split(' ').map { MediaTitle.normalize(it) }.filter { it.length >= 2 }
        if (tokens.isEmpty()) return emptyList()
        return recommendations.filter { card ->
            val name = MediaTitle.normalize(card.name)
            tokens.all { name.contains(it) }
        }
    }
}
