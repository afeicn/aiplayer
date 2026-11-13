package com.afeicn.aiplayer

/**
 * SharedPreferences 的最小整数读写口。
 * 抽出来只为让「剧名 → 上次看到第几集」的读写能用纯 JVM 单测覆盖，不引入 Robolectric。
 */
internal interface IntPreferences {
    fun getInt(key: String, defaultValue: Int): Int
    fun putInt(key: String, value: Int)
    fun keys(): Set<String>
    fun remove(key: String)
}

/** 集号进度的 key 规则：读写都先走 [MediaTitle.clean]，中文/空格/HTML 残渣不会造成两套 key。 */
internal object EpisodeProgressKeys {
    const val EP_PREFIX = "ep:"
    const val TOTAL_PREFIX = "eptotal:"
    fun episode(title: String): String = EP_PREFIX + MediaTitle.clean(title)
    fun total(title: String): String = TOTAL_PREFIX + MediaTitle.clean(title)
}

/**
 * 「剧名 → 上次看到第几集」的持久化。
 *
 * 写入方：播放页真正起播某一集时；选集面板点播时（它知道集数总量，顺带写总集数）。
 * 读取方：首页继续播放/最近浏览、详情页续播按钮、选集面板高亮。
 *
 * 同一部剧在不同来源/不同页面拿到的标题常带不同标记（`我不是大师` 与 `我不是大师[全集]`），
 * 早期版本因此落过两把键，续播读到的进度互相看不见。现在：
 *  - 写入前先找已存在的同剧键（[MediaTitle.sameProgressSeries]，只差画质/完结/评分/类型标签算同剧），
 *    进度永远写进那把「值最大」的键，不再产生新的分裂键；
 *  - 读取时同剧键取最大有效值；
 *  - [mergeVariantKeys] 在启动时把历史遗留的分裂键并成一把（集号取大、总集数取大）。
 * 季名不同（`庆余年[第一季]` / `庆余年[第二季]`）不算同剧，绝不合并。
 *
 * 越界值处理：读取时集号 > 已知总集数就按 0（无记录）处理，但**不回写归零**——
 * 源上在线抓到的集数会波动、可能小于离线进度，回写 0 会把真进度抹掉
 * （看到第 12 集 → 某次只抓到 10 集 → 抹 0 → 播第 1 集 → 回写 1，之后离线续播也从头看）。
 * 盘上保留原值，更大的总集数（离线库）随时能把它判回有效。
 * [save]/[sanitized] 记录总集数只增不减，防止小集数把大集数覆盖后再误判。
 * 老数据从未记录过总集数时无法判断是否越界，等选集面板拿到集数后会补做一次校验。
 */
internal class EpisodeIndexStore(private val prefs: IntPreferences) {

    /** 保存某剧看到第几集；[totalEpisodes] > 0 时顺带记住总集数，供后续越界校验。 */
    fun save(title: String, episodeIndex: Int, totalEpisodes: Int = 0) {
        val clean = MediaTitle.clean(title)
        if (clean.isEmpty()) return
        val name = canonicalTitle(clean)
        prefs.putInt(EpisodeProgressKeys.episode(name), episodeIndex.coerceAtLeast(0))
        if (totalEpisodes > prefs.getInt(EpisodeProgressKeys.total(name), 0)) {
            prefs.putInt(EpisodeProgressKeys.total(name), totalEpisodes)
        }
    }

    /** 读取上次看到第几集；0 = 没有记录或记录越界。同剧的分裂键取最大有效值。 */
    fun lastOf(title: String): Int {
        val clean = MediaTitle.clean(title)
        if (clean.isEmpty()) return 0
        var best = validAt(clean)
        for (name in variantTitles(clean)) {
            val value = validAt(name)
            if (value > best) best = value
        }
        return best
    }

    /**
     * 已知总集数时读取并校验：越界值按 0 处理但**不回写**，总集数只增不减地记住。
     * 选集面板/首页拿到的集数可能是源上的波动值，不能用来销毁盘上的进度原值。
     */
    fun sanitized(title: String, totalEpisodes: Int): Int {
        val clean = MediaTitle.clean(title)
        if (clean.isEmpty() || totalEpisodes <= 0) return lastOf(title)
        val name = canonicalTitle(clean)
        if (totalEpisodes > prefs.getInt(EpisodeProgressKeys.total(name), 0)) {
            prefs.putInt(EpisodeProgressKeys.total(name), totalEpisodes)
        }
        return validAt(name)
    }

    /**
     * 启动时合并历史遗留的同剧分裂键：集号与总集数都取最大，保留「进度最大」那把键，其余删除。
     * 只处理 `ep:` 键能对上的组；某标题只剩 `eptotal:` 的孤儿键留着不动（无害）。
     */
    fun mergeVariantKeys() {
        val groups = existingEpisodeTitles()
            .groupBy { MediaTitle.progressSeriesKey(it) }
            .filter { (core, titles) -> core.isNotEmpty() && titles.size > 1 }
        for ((_, titles) in groups) {
            val ordered = titles.sortedWith(
                compareByDescending<String> { prefs.getInt(EpisodeProgressKeys.episode(it), 0) }
                    .thenByDescending { prefs.getInt(EpisodeProgressKeys.total(it), 0) }
                    .thenBy { it }
            )
            val keep = ordered.first()
            for (drop in ordered.drop(1)) {
                val ep = maxOf(prefs.getInt(EpisodeProgressKeys.episode(keep), 0),
                    prefs.getInt(EpisodeProgressKeys.episode(drop), 0))
                if (ep > 0) prefs.putInt(EpisodeProgressKeys.episode(keep), ep)
                val total = maxOf(prefs.getInt(EpisodeProgressKeys.total(keep), 0),
                    prefs.getInt(EpisodeProgressKeys.total(drop), 0))
                if (total > 0) prefs.putInt(EpisodeProgressKeys.total(keep), total)
                prefs.remove(EpisodeProgressKeys.episode(drop))
                prefs.remove(EpisodeProgressKeys.total(drop))
            }
        }
    }

    /**
     * 下载标题整理后，把这部剧的进度键换到新剧名上（老键连带它的分裂键一并清掉）。
     *
     * 不搬就成了「这部剧没播过」：老键是源上那串垃圾标题，整理后按干净剧名读进度，
     * 看到第 12 集会退回第 1 集。搬的是盘上原值而不是掩蔽后的 0，越界值照旧只掩不改。
     * 新键已经有进度时取较大者——改名前后可能各记过一把，进度回退比多记一次糟。
     */
    fun moveTitle(from: String, to: String) {
        val source = MediaTitle.clean(from)
        val target = MediaTitle.clean(to)
        if (source.isEmpty() || target.isEmpty()) return
        // 只差「[全集]」这类标记时本来就是同一把键，没什么可搬，硬搬反而会把键删掉。
        if (MediaTitle.sameProgressSeries(source, target)) return
        val dest = canonicalTitle(target)
        val outdated = (listOf(source) + variantTitles(source)).distinct()
        val movedEpisode = outdated.maxOf { prefs.getInt(EpisodeProgressKeys.episode(it), 0) }
        val movedTotal = outdated.maxOf { prefs.getInt(EpisodeProgressKeys.total(it), 0) }
        if (movedEpisode > prefs.getInt(EpisodeProgressKeys.episode(dest), 0)) {
            prefs.putInt(EpisodeProgressKeys.episode(dest), movedEpisode)
        }
        if (movedTotal > prefs.getInt(EpisodeProgressKeys.total(dest), 0)) {
            prefs.putInt(EpisodeProgressKeys.total(dest), movedTotal)
        }
        outdated.forEach {
            prefs.remove(EpisodeProgressKeys.episode(it))
            prefs.remove(EpisodeProgressKeys.total(it))
        }
    }

    /** 写入前定位：已有同剧键时写进「进度最大」的那把，避免同一部剧攒出多把键；没有就用清洗后的标题。 */
    private fun canonicalTitle(clean: String): String {
        val variants = existingEpisodeTitles().filter { it == clean || MediaTitle.sameProgressSeries(it, clean) }
        if (variants.isEmpty()) return clean
        return variants.maxWith(
            compareBy<String> { prefs.getInt(EpisodeProgressKeys.episode(it), 0) }
                .thenByDescending { prefs.getInt(EpisodeProgressKeys.total(it), 0) }
                .thenByDescending { it }
        )
    }

    /** 已存在的同剧分裂键标题（不含与 [clean] 完全相同的键）。 */
    private fun variantTitles(clean: String): List<String> =
        existingEpisodeTitles()
            .filter { it != clean && MediaTitle.sameProgressSeries(it, clean) }

    private fun existingEpisodeTitles(): List<String> =
        prefs.keys()
            .filter { it.startsWith(EpisodeProgressKeys.EP_PREFIX) && it.length > EpisodeProgressKeys.EP_PREFIX.length }
            .map { it.substring(EpisodeProgressKeys.EP_PREFIX.length) }

    private fun validAt(name: String): Int = PlaybackProgressRules.validEpisode(
        prefs.getInt(EpisodeProgressKeys.episode(name), 0),
        prefs.getInt(EpisodeProgressKeys.total(name), 0)
    )
}
