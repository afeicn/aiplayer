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
 *  - 写入前先找已存在的同剧键（[MediaTitle.sameProgressSeries]，只差画质/完结标记算同剧），
 *    进度永远写进那把「值最大」的键，不再产生新的分裂键；
 *  - 读取时同剧键取最大有效值；
 *  - [mergeVariantKeys] 在启动时把历史遗留的分裂键并成一把（集号取大、总集数取大）。
 * 季名不同（`庆余年[第一季]` / `庆余年[第二季]`）不算同剧，绝不合并。
 *
 * 越界值处理：只要曾记录过该剧总集数，读取时发现集号 > 总集数就按 0（无记录）处理；
 * [sanitized] 还会把这个 0 回写，避免脏值一直留在 prefs 里。
 * 老数据从未记录过总集数时无法判断是否越界，等选集面板拿到集数后会补做一次校验。
 */
internal class EpisodeIndexStore(private val prefs: IntPreferences) {

    /** 保存某剧看到第几集；[totalEpisodes] > 0 时顺带记住总集数，供后续越界校验。 */
    fun save(title: String, episodeIndex: Int, totalEpisodes: Int = 0) {
        val clean = MediaTitle.clean(title)
        if (clean.isEmpty()) return
        val name = canonicalTitle(clean)
        prefs.putInt(EpisodeProgressKeys.episode(name), episodeIndex.coerceAtLeast(0))
        if (totalEpisodes > 0) prefs.putInt(EpisodeProgressKeys.total(name), totalEpisodes)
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
     * 已知总集数时读取并校验：越界值按 0 处理且回写，顺便记住总集数。
     * 选集面板/首页拿到离线剧总集数时调用，完成「启动后发现脏数据就归零」。
     */
    fun sanitized(title: String, totalEpisodes: Int): Int {
        val clean = MediaTitle.clean(title)
        if (clean.isEmpty() || totalEpisodes <= 0) return lastOf(title)
        val name = canonicalTitle(clean)
        if (prefs.getInt(EpisodeProgressKeys.total(name), 0) != totalEpisodes) {
            prefs.putInt(EpisodeProgressKeys.total(name), totalEpisodes)
        }
        val raw = prefs.getInt(EpisodeProgressKeys.episode(name), 0)
        val valid = PlaybackProgressRules.validEpisode(raw, totalEpisodes)
        if (valid != raw) prefs.putInt(EpisodeProgressKeys.episode(name), valid)
        return valid
    }

    /**
     * 启动时合并历史遗留的同剧分裂键：集号与总集数都取最大，保留「进度最大」那把键，其余删除。
     * 只处理 `ep:` 键能对上的组；某标题只剩 `eptotal:` 的孤儿键留着不动（无害）。
     */
    fun mergeVariantKeys() {
        val groups = existingEpisodeTitles()
            .groupBy { MediaTitle.progressCore(it) }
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
