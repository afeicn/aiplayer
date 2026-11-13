package com.afeicn.aiplayer

internal object PlaybackProgressRules {
    /** 断点存储 key：按条目 uri 区分（同一部剧的不同集互不覆盖）。抽出来供单测锁定格式。 */
    fun positionKey(uri: String): String = "pos:$uri"

    fun resumePosition(sameMedia: Boolean, livePosition: Long, savedPosition: Long): Long =
        (if (sameMedia) livePosition else savedPosition).coerceAtLeast(0L)

    fun saveOutgoing(oldId: String?, newId: String?): Boolean = oldId != null && oldId != newId

    /**
     * 集号合法性：非正数一律视为没有记录；已知总集数时，超过总集数的历史脏值也归零。
     * [totalEpisodes] <= 0 表示总量未知，此时无法判断上界，只校验下界。
     */
    fun validEpisode(raw: Int, totalEpisodes: Int): Int = when {
        raw <= 0 -> 0
        totalEpisodes > 0 && raw > totalEpisodes -> 0
        else -> raw
    }

    /**
     * 在线续播选集：目标集在源上缺失（集数波动、更新滞后）时取目标本身，
     * 没有就取紧随其后的最小集，再没有取可用里最新的一集——绝不退回第 1 集从头看。
     * target 为 0（无记录）时自然落到第 1 集。列表空返回 null。
     */
    fun resumeEpisodeOrNearest(episodeIndexes: List<Int>, target: Int): Int? {
        if (episodeIndexes.isEmpty()) return null
        if (target in episodeIndexes) return target
        episodeIndexes.filter { it > target }.minOrNull()?.let { return it }
        return episodeIndexes.maxOrNull()
    }

    /**
     * 离线队列的起播位置（下标，队列与三个列表按同一顺序一一对应）：
     * 优先落在「上次播到第几集」记录对应的那一集；该集没下载就退到它之前最近的一集；
     * 没有集号记录（或都对不上）才用断点记录兜底——取第一条有断点的集；都没有从第一集起播。
     * 断点兜底不能取「最后一条断点」：断点没有时效，回看重播会把旧记录顶成新进度。
     */
    fun offlineResumeIndex(
        episodeNumbers: List<Int?>,
        lastEpisode: Int,
        positions: List<Long>
    ): Int {
        if (lastEpisode > 0) {
            val exact = episodeNumbers.indexOfFirst { it == lastEpisode }
            if (exact >= 0) return exact
            val before = episodeNumbers.indices
                .filter { (episodeNumbers[it] ?: 0) in 1 until lastEpisode }
                .maxByOrNull { episodeNumbers[it]!! }
            if (before != null) return before
        }
        val positioned = positions.indexOfFirst { it > 0L }
        if (positioned >= 0) return positioned
        // 目标集与更早的集都不在队列、也没有任何断点（下载库判定还没稳定时常发生）：
        // 取离记录最近、更新的那一集，而不是退回队列头从第 1 集重看。
        if (lastEpisode > 0) {
            val after = episodeNumbers.indices
                .filter { (episodeNumbers[it] ?: 0) > lastEpisode }
                .minByOrNull { episodeNumbers[it]!! }
            if (after != null) return after
        }
        return 0
    }

    /**
     * 从逐集断点反推真实看到第几集：返回断点超过 [minPositionMs] 的最大集号（0 = 没有任何断点）。
     * 集号记录被覆盖成第 1 集时，断点是唯一还能证明看到第几集的证据。
     */
    fun inferredEpisodeFromPositions(
        episodeNumbers: List<Int?>,
        positions: List<Long>,
        minPositionMs: Long = 5_000L
    ): Int = episodeNumbers.indices
        .filter { (positions.getOrNull(it) ?: 0L) > minPositionMs }
        .mapNotNull { episodeNumbers[it] }
        .maxOrNull() ?: 0

    /**
     * 校正集号记录：记录 ≤1（没记录，或已被覆盖成第 1 集）而断点显示看到更后面时用断点值。
     * 只在记录 ≤1 时触发，因此正常进度（包括往后看的）永远不会被改。
     */
    fun repairedEpisode(recorded: Int, inferred: Int): Int =
        if (recorded <= 1 && inferred >= 2) inferred else recorded
}
