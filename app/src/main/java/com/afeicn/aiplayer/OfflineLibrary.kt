package com.afeicn.aiplayer

/**
 * 已完成的离线下载 → 媒体库条目的纯映射层。
 *
 * 离线缓存的内容是分片缓存（SimpleCache + DownloadManager），不是单个 mp4 文件，
 * 所以不能靠扫文件进媒体库。这里把 [OfflineDownloadManager.downloads] 里状态为
 * COMPLETED 的下载索引映射成媒体条目，供「已下载」分组展示、选集「已下载」角标、
 * 去重与已下载判定使用。全部是纯函数（只依赖字符串与数据类），不碰 Android 框架。
 */

/** 一条已下载的媒体（映射到媒体库展示；播放复用 [OfflineItem.toMediaEntry] 的离线链路）。 */
data class DownloadedEpisode(
    val id: String,
    val title: String,
    val episodeName: String,
    val episodeNumber: Int?,
    val sizeBytes: Long,
    val completedAt: Long,
    val cover: String,
    val item: OfflineItem,
    /** 该剧已知总集数（选集下载时记录；0 表示未知）。 */
    val totalEpisodes: Int = 0,
    /** 季号（0 表示没有季；存量迁移后来自 [OfflineItem.season]）。 */
    val season: Int = 0
) {
    /** 播放用的媒体条目（离线只读缓存；Uri 由 UI 层解析，保持本类为纯数据）。 */
    fun mediaEntry(): MediaEntry = item.toMediaEntry()
}

/** 按剧名折叠的一张卡：同一部剧的多集收在一起。 */
data class DownloadedSeries(
    val title: String,
    val episodes: List<DownloadedEpisode>,
    val cover: String = "",
    /** 这部剧的来源详情页地址（「继续下载」凭它重抓集数；老数据为空）。 */
    val detailUrl: String = "",
    /** 来源名（重建 [OnlineVideoSource] 用）。 */
    val sourceName: String = "",
    /** 这部剧的简介（各集里第一个非空的 [OfflineItem.blurb]；空表示没有）。 */
    val blurb: String = "",
    /** 媒体类型（音频剧走音频解析路径）。 */
    val kind: MediaKind = MediaKind.VIDEO
) {
    val downloadedCount: Int get() = episodes.size

    /** 带来源线索的那一条（「继续下载」的取数对象）；空表示整张卡都是没有来源信息的老数据。 */
    val sourceItem: OfflineItem? get() = episodes.firstOrNull { ContinueDownloadRules.canContinue(it.item.detailUrl) }?.item

    /**
     * 能否「继续下载」：只要这部剧有已下载的集就显示入口。
     * 老数据没有 [OfflineItem.detailUrl] 时点了会先按剧名 + 站点兜底定位详情页。
     */
    val canContinueDownload: Boolean get() = episodes.isNotEmpty()

    /** 已知总集数（选集下载时记录，0 表示未知）。 */
    val totalEpisodes: Int get() = episodes.map { it.totalEpisodes }.maxOrNull() ?: 0

    val totalSizeBytes: Long get() = episodes.sumOf { it.sizeBytes }

    val newestCompletedAt: Long get() = episodes.maxOfOrNull { it.completedAt } ?: 0L

    /** 已下载的最新一集（先比季再比集号；0 季表示无季）。 */
    val latestEpisode: DownloadedEpisode? get() =
        episodes.maxWithOrNull(compareBy({ it.season }, { it.episodeNumber ?: 0 }))

    /**
     * 卡上标注文案：写「下载到第几集」而不是「已下载几集」——
     * 看过删掉的集不计入，数量统计没有意义，最高集号才反映下载进度。
     * 集号是季内的，一部里混多季时集号会互相打架，退回数量标注；单季带季号时标注写清是哪季。
     */
    val countLabel: String get() {
        val latest = latestEpisode
        val seasons = episodes.map { it.season }.distinct()
        if (latest?.episodeNumber == null || seasons.size > 1) return "已下载 $downloadedCount 集"
        val seasonPrefix = if (latest.season > 0) "第${latest.season}季 " else ""
        val max = latest.episodeNumber
        return if (totalEpisodes > max) "共 $totalEpisodes 集，${seasonPrefix}下载到第 $max 集"
        else "${seasonPrefix}下载到第 $max 集"
    }
}

object OfflineLibrary {

    /** 只保留已完成的下载任务。 */
    fun completed(downloads: List<OfflineDownload>): List<OfflineDownload> =
        downloads.filter { it.state == DownloadTaskState.COMPLETED }

    /** 从集名（或标题）解析集号：「第01集」→1、「EP01」→1、「音频3」→3、中文数字「第十一集」→11。 */
    fun episodeNumber(name: String): Int? = EpisodeNaming.episodeNumber(name)

    /** 单条已完成下载 → 媒体条目；剧名先做 HTML 残渣清洗（历史脏数据也能正常展示与聚合）。 */
    fun toEpisode(download: OfflineDownload): DownloadedEpisode {
        val item = download.item
        val title = MediaTitle.clean(item.title)
        val episodeName = MediaTitle.clean(item.episodeName)
        // 迁移后的结构化字段优先；老数据（字段为 0）继续从集名/标题兜底解析。
        val number = item.episodeNumber.takeIf { it > 0 }
            ?: episodeNumber(episodeName)
            ?: episodeNumber(title)
        val season = item.season.takeIf { it > 0 }
            ?: EpisodeNaming.splitSeason(title).number
            ?: 0
        return DownloadedEpisode(
            id = item.id,
            title = title,
            episodeName = episodeName,
            episodeNumber = number,
            sizeBytes = download.downloadedBytes.takeIf { it > 0 } ?: download.totalBytes,
            completedAt = download.completedAt.takeIf { it > 0 } ?: item.createdAt,
            cover = item.cover,
            item = item,
            totalEpisodes = item.totalEpisodes,
            season = season
        )
    }

    /**
     * 下载条目的显示标题（统一命名规则，见 [EpisodeNaming.displayName]）：
     *
     *  - 无季：「剧名 第集号集」（集号整数不补零）→「我不是大师 第1集」；
     *  - 有季：「剧名 S季 第集号集」→「我不是大师 S1 第1集」（季从标题识别并剥掉）；
     *  - 剧名清洗沿用 [MediaTitle]，并去掉 `[全集]`/`[完结]`/`[更新至24集]` 这类尾部状态标注；
     *  - 没有集号时退回原集名，剧名与集名都空时退回「未命名」，绝不出空标题。
     *
     * 视频与音频用同一套规则（音频不再单独写「音频 · 第 N 段」）。
     * [kind] 仅为调用点兼容保留，不影响命名。
     */
    fun displayTitle(title: String, episodeName: String, episodeNumber: Int?, kind: MediaKind): String =
        EpisodeNaming.displayName(title, episodeName, episodeNumber)

    /** [DownloadedEpisode] 的显示标题，见 [displayTitle]。 */
    fun displayTitle(episode: DownloadedEpisode, inDirectory: Boolean = false): String =
        EpisodeNaming.displayName(
            episode.title,
            episode.episodeName,
            episode.episodeNumber,
            inDirectory,
            season = episode.season.takeIf { it > 0 }
        )

    /** 目录模式（文件已在以剧名命名的目录里）的文件名：只出 `{集号}` 或 `S{季}-{集号}`。 */
    fun fileName(episode: DownloadedEpisode): String = EpisodeNaming.fileName(
        episode.title, episode.episodeName, episode.episodeNumber, episode.season.takeIf { it > 0 }
    )

    /** 已完成下载 → 媒体条目列表（可选按媒体类型过滤），去重后按「剧名 + 集号数值」排序。 */
    fun episodes(downloads: List<OfflineDownload>, kind: MediaKind? = null): List<DownloadedEpisode> {
        val mapped = completed(downloads)
            .filter { kind == null || it.item.kind == kind }
            .map(::toEpisode)
        return dedupe(mapped).sortedWith(EpisodeNaming.EPISODE_ORDER)
    }

    /** 去重：先按下载 id 去重，再按（剧名 + 集号）去重（同一集多源只留第一条）。 */
    fun dedupe(episodes: List<DownloadedEpisode>): List<DownloadedEpisode> {
        val byId = LinkedHashMap<String, DownloadedEpisode>()
        episodes.forEach { byId.putIfAbsent(it.id, it) }
        val byEpisode = LinkedHashMap<String, DownloadedEpisode>()
        byId.values.forEach { e ->
            val key = "${MediaTitle.clean(e.title).lowercase()}\u0000${e.episodeNumber}"
            byEpisode.putIfAbsent(key, e)
        }
        return byEpisode.values.toList()
    }

    /** 按剧名分组折叠：同一部剧的多集收成一张卡（剧名先清洗，历史脏标题也能聚到一起）。 */
    fun groupByTitle(episodes: List<DownloadedEpisode>): List<DownloadedSeries> =
        episodes.groupBy { MediaTitle.clean(it.title) }
            .map { (rawTitle, list) ->
                val title = MediaTitle.clean(rawTitle)
                val ordered = list.sortedWith(EpisodeNaming.WITHIN_SERIES)
                // 来源线索取「有详情页」的那一条：同一部剧多集下载时它们写的都是同一个详情页。
                val source = list.firstOrNull { ContinueDownloadRules.canContinue(it.item.detailUrl) }
                    ?: list.firstOrNull()
                DownloadedSeries(
                    title = title,
                    episodes = ordered,
                    cover = list.firstOrNull { it.cover.isNotBlank() }?.cover.orEmpty(),
                    blurb = list.firstOrNull { it.item.blurb.isNotBlank() }?.item?.blurb.orEmpty(),
                    detailUrl = source?.item?.detailUrl?.trim().orEmpty(),
                    sourceName = source?.item?.sourceName.orEmpty(),
                    kind = source?.item?.kind ?: MediaKind.VIDEO
                )
            }
            .sortedBy { it.title.lowercase() }

    /**
     * 下载管理「已完成」页签按剧分组：只取已完成任务，按清洗后剧名聚拢（口径同 [groupByTitle]），
     * 组内保持下载列表原序。给「按剧整体删除」用。
     */
    fun groupCompletedTasks(downloads: List<OfflineDownload>): List<Pair<String, List<OfflineDownload>>> =
        downloads.filter { it.state == DownloadTaskState.COMPLETED }
            .groupBy { MediaTitle.clean(it.item.title) }
            .toList()
            .sortedBy { it.first.lowercase() }

    /**
     * 下载管理里点开某条已完成任务：返回它所属的整剧（只含已完成集，排序同 [groupByTitle]）
     * 与这集在队列里的起点下标。同一集多源重复、被 [dedupe] 合并掉的记录点不到时，
     * 退回「只播这一集」的队列（下标 0）。
     */
    fun playbackQueueFor(downloads: List<OfflineDownload>, downloadId: String): Pair<DownloadedSeries, Int>? {
        val episode = completed(downloads).firstOrNull { it.item.id == downloadId }?.let(::toEpisode) ?: return null
        val series = groupByTitle(episodes(downloads))
            .firstOrNull { candidate -> candidate.episodes.any { it.id == downloadId } }
            ?: groupByTitle(listOf(episode)).first()
        return series to series.episodes.indexOfFirst { it.id == downloadId }.coerceAtLeast(0)
    }

    /** 已下载 URL 集合（归一化 trim 后精确匹配，供「已下载」标记 / 判定）。 */
    fun downloadedUrls(downloads: List<OfflineDownload>): Set<String> =
        completed(downloads).map { it.item.url.trim() }.toSet()

    /** 判定某条 URL 是否已下载。 */
    fun isDownloaded(url: String, downloadedUrls: Set<String>): Boolean =
        url.trim() in downloadedUrls

    /** 某部剧已下载的集号集合（供选集网格打「已下载」角标）。 */
    fun downloadedEpisodeNumbers(downloads: List<OfflineDownload>, title: String): Set<Int> =
        episodes(downloads).filter { sameSeries(it, title) }.mapNotNull { it.episodeNumber }.toSet()

    /**
     * 某部剧每集在下载体系里的「当前状态」（供选集网格角标与防重复）。
     *
     * 集号优先取占位记录里的 [OfflineItem.resolveIndex]（获取地址中/失败任务没有真实地址，靠它定位），
     * 否则从集名/标题解析。同一集多源并存时，取「更靠前」的状态（已完成 > 下载中 > 获取地址中 >
     * 排队 > 暂停等待 > 失败），保证「已下载」优先于「还在下」优先于「可重下」。
     */
    fun episodeStatuses(downloads: List<OfflineDownload>, title: String): Map<Int, DownloadTaskState> {
        val result = mutableMapOf<Int, DownloadTaskState>()
        for (download in downloads) {
            if (!sameSeries(download.item, title)) continue
            val index = (download.item.resolveIndex.takeIf { it > 0 })
                ?: (download.item.episodeNumber.takeIf { it > 0 })
                ?: episodeNumber(download.item.episodeName)
                ?: episodeNumber(download.item.title)
                ?: continue
            result[index] = mergeState(result[index], download.state)
        }
        return result
    }

    /** 同集多源并存时取更靠前的状态（已完成 > 下载中 > 获取地址中 > 排队 > 暂停等待 > 失败）。 */
    private fun mergeState(prev: DownloadTaskState?, next: DownloadTaskState): DownloadTaskState {
        if (prev == null) return next
        if (prev == DownloadTaskState.COMPLETED || next == DownloadTaskState.COMPLETED) return DownloadTaskState.COMPLETED
        return if (stateRank(next) >= stateRank(prev)) next else prev
    }

    private fun stateRank(state: DownloadTaskState): Int = when (state) {
        DownloadTaskState.COMPLETED -> 6
        DownloadTaskState.DOWNLOADING -> 5
        DownloadTaskState.RESOLVING -> 4
        DownloadTaskState.QUEUED -> 3
        DownloadTaskState.PAUSED -> 2
        DownloadTaskState.WAITING_NETWORK, DownloadTaskState.WAITING_WIFI -> 1
        DownloadTaskState.FAILED, DownloadTaskState.REMOVED -> 0
    }

    /**
     * 某部剧某一集的已下载条目（未下载返回 null）：优先按集号，集号缺失时按集名回退。
     * 选集面板点已下载集时用它直接离线播放，不再回网络解析。
     */
    fun downloadedEpisode(
        downloads: List<OfflineDownload>,
        title: String,
        index: Int,
        episodeName: String = ""
    ): DownloadedEpisode? =
        episodes(downloads).firstOrNull { e ->
            sameSeries(e, title) &&
                ((e.episodeNumber != null && e.episodeNumber == index) ||
                    (episodeName.isNotBlank() && e.episodeName == episodeName))
        }

    /** 某部剧的某一集是否已下载：优先按集号，集号缺失时按集名回退。 */
    fun isEpisodeDownloaded(
        downloads: List<OfflineDownload>,
        title: String,
        index: Int,
        episodeName: String = ""
    ): Boolean = downloadedEpisode(downloads, title, index, episodeName) != null

    /**
     * 一条下载记录属不属于这部剧。
     *
     * 除了当前剧名，还要比 [OfflineItem.aliases]：名字整理过之后记录里只剩干净剧名，
     * 而选集面板传进来的是**源站那串原始标题**（站名 + 画质 + 别名），只比新名会让「已下载」角标失效。
     * 最后一层包含关系是给多源变体兜底的：源站的脏标题里通常原样包含整理后的干净剧名，
     * 但两三个字的名字太容易误伤，所以只有够长的名字才允许这么比。
     */
    private fun sameSeries(item: OfflineItem, title: String): Boolean {
        if (sameTitle(item.title, title)) return true
        if (item.aliases.any { sameTitle(it, title) }) return true
        val stored = MediaTitle.normalize(MediaTitle.core(item.title))
        val incoming = MediaTitle.normalize(MediaTitle.core(title))
        return stored.length >= 4 && incoming.length > stored.length && incoming.contains(stored)
    }

    private fun sameSeries(episode: DownloadedEpisode, title: String): Boolean = sameSeries(episode.item, title)

    /** 剧名归一化比对（先洗掉 HTML 残渣，再忽略空白与大小写）。 */
    /**
     * 同一部剧判定：先剥 `[全集]`/`（第一季）` 这类附加标记再比。
     * 下载条目存的是清洗后的剧名，搜索/详情页标题常带标记（如「我不是大师[全集]」），
     * 不剥标记会让选集网格认不出已下载集。
     */
    fun sameTitle(a: String, b: String): Boolean {
        // 搜索页给的标题常带评分、集数状态和类型标签（`9.0 第12集已完结 把黑夜点燃 悬疑剧`），
        // seriesKey 把这些噪声剥掉后与详情页的干净剧名对齐；否则已下载角标整片不显示。
        val left = MediaTitle.seriesKey(a)
        val right = MediaTitle.seriesKey(b)
        return left.isNotEmpty() && left == right
    }
}
