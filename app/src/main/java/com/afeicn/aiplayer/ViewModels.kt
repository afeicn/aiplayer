package com.afeicn.aiplayer

import android.app.Application
import android.content.ComponentName
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.random.Random

/**
 * 各页面的状态层：把迁移过来的业务模块（搜索引擎、下载管理、离线库）接到 Compose UI。
 * UI 只消费这里的 StateFlow 并回调动作，不直接碰业务类。
 */

// ==================== 搜索 ====================

data class SearchUiState(
    val searching: Boolean = false,
    val results: List<AggregatedVod> = emptyList(),
    val history: List<SearchHistoryEntry> = emptyList(),
    /** 网络失败的源数（与「没结果」区分展示）。 */
    val failedSources: Int = 0,
    val noEnabledSources: Boolean = false,
    /** 本次结果里是否有源走了 AI 兜底解析。 */
    val aiAssisted: Boolean = false,
    /** 搜索降级说明：结果不是关键词直接搜出来的时，告诉用户这些结果是怎么来的。 */
    val searchNote: String? = null,
    /**
     * 本次被跳过的源（封锁 / 验证冷却 / 网络冷却），每条一句原因。
     * 单独存成列表而不是拼好的长句：界面默认折叠成一行，点开才逐条显示。
     */
    val skippedSources: List<String> = emptyList(),
    val error: String? = null,
    /** 发现页无关键词时的推荐流：真跑跨源搜索得到，不是内置假数据。 */
    val recommendations: List<AggregatedVod> = emptyList(),
    val recommendationsLoading: Boolean = false
)

class SearchViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(
        SearchUiState(
            history = AppContainer.searchHistory.entries(),
            noEnabledSources = AppContainer.sourceStore.sources().none { it.enabled }
        )
    )
    val state: StateFlow<SearchUiState> = _state.asStateFlow()

    private var recommendJob: Job? = null

    /**
     * 卡片滚进视野才补这一部的海报：一次搜索动辄几十上百条，一次全打元数据站没必要，
     * 用户真正看到的就是滚到的那些。并发闸、单次 5s 超时、同名去重与缓存都在
     * [PosterMetadataRepository] 里，重复调用不会变成重复请求。
     *
     * 元数据源命中就直接替换原站图（订阅源的列表页基本不给图，实测一整屏全是占位块）；
     * 没命中保持原站图，两处都没有由 `CoverImage` 画占位图。贴回按片名而不是下标——
     * 免得补图期间用户又搜了一次，把图贴到新的结果列表上。
     */
    fun ensurePoster(vod: AggregatedVod) {
        val name = vod.name.trim()
        if (name.isEmpty() || vod.pic.isNotBlank()) return
        val meta = AppContainer.posterMetadata
        val cached = meta.cachedPic(name, vod.year)
        if (cached.isNotBlank()) {
            applyPoster(name, cached)
            return
        }
        if (!meta.enabled()) return
        viewModelScope.launch(Dispatchers.IO) {
            val pic = meta.poster(name, vod.year)
            if (pic.isNotBlank()) applyPoster(name, pic)
        }
    }

    /** 海报后到时按名字替换结果与推荐两份列表里的那张卡；卡已被新结果顶掉就不动。 */
    private fun applyPoster(name: String, pic: String) {
        val current = _state.value
        if (current.results.none { it.name == name } && current.recommendations.none { it.name == name }) return
        _state.value = current.copy(
            results = current.results.map { if (it.name == name) it.copy(pic = pic) else it },
            recommendations = current.recommendations.map { if (it.name == name) it.copy(pic = pic) else it }
        )
    }

    fun search(rawKeyword: String) {
        val keyword = SearchHistoryRules.sanitize(rawKeyword) ?: return
        val history = AppContainer.searchHistory.record(keyword)
        val enabled = AppContainer.sourceStore.sources().count { it.enabled }
        if (enabled == 0) {
            _state.value = _state.value.copy(
                searching = false, results = emptyList(), history = history,
                noEnabledSources = true, error = null, searchNote = null, skippedSources = emptyList()
            )
            return
        }
        _state.value = _state.value.copy(
            searching = true, history = history, error = null,
            noEnabledSources = false, searchNote = null, skippedSources = emptyList()
        )
        viewModelScope.launch {
            val fallback = AppContainer.aiSearchFallbackOrNull()
            val report = runCatching { withContext(Dispatchers.IO) { AppContainer.searchEngine.search(keyword, aiFallback = fallback) } }
            report.fold(
                onSuccess = { result ->
                    // 先按源统计拦截量再聚合：整库是成人内容的源要在这里被下线，
                    // 而不是每次搜索都拦一遍、源还留着。
                    var filtered = result.hits.count { ContentFilter.blocked(it) }
                    var takenOffline = AppContainer.sourceContentGuard.review(result.hits)
                    var cards = VodAggregator.aggregate(result.hits)
                    var failed = result.outcomes.count { !it.success }
                    var aiAssisted = result.outcomes.any { it.aiAssisted }
                    var note: String? = null
                    if (cards.isEmpty()) {
                        // 降级①：推荐流本身就是短关键词真实跨源搜索的聚合结果，
                        // 「斗罗大陆剧场版 剑道尘心」这类全名源上搜不到、推荐里却往往就有，
                        // 先本地匹配，零网络。
                        val local = RecommendationRules.matchByTitle(_state.value.recommendations, keyword)
                        if (local.isNotEmpty()) {
                            cards = local
                            note = "「$keyword」没直接搜到，为你推荐里有同名作品"
                        } else {
                            // 降级②：换更短的候选关键词逐个重搜（剥标记、取空格分段）。
                            for (key in MediaTitle.searchKeys(keyword).drop(1)) {
                                val retry = runCatching {
                                    withContext(Dispatchers.IO) { AppContainer.searchEngine.search(key, aiFallback = fallback) }
                                }.getOrNull() ?: continue
                                failed = retry.outcomes.count { !it.success }
                                aiAssisted = retry.outcomes.any { it.aiAssisted }
                                filtered += retry.hits.count { ContentFilter.blocked(it) }
                                takenOffline += AppContainer.sourceContentGuard.review(retry.hits)
                                val retryCards = VodAggregator.aggregate(retry.hits)
                                if (retryCards.isNotEmpty()) {
                                    cards = retryCards
                                    note = "「$keyword」没直接搜到，按「$key」搜到这些"
                                    break
                                }
                            }
                        }
                    }
                    // 被跳过的源（站方封锁 / 挑战失败冷却）给一句人话，别让用户以为「没结果」。
                    // 拦了多少、下线了谁也要说清楚：结果变少了却不解释，用户会以为源坏了。
                    val filteredNote = filtered.takeIf { it > 0 }?.let { "已过滤 $it 条不适宜内容" }
                    val offlineNote = takenOffline.distinct().takeIf { it.isNotEmpty() }
                        ?.let { "${it.joinToString("、")} 触碰内容红线，已自动下线" }
                    // 降级说明、过滤与下线常显；被跳过源的逐条原因收进折叠块，
                    // 十几个源各一句时，结果列表被一屏红字顶走就没法看了。
                    val finalNote = listOfNotNull(note, filteredNote, offlineNote)
                        .joinToString("；")
                        .ifBlank { null }
                    _state.value = _state.value.copy(
                        searching = false,
                        results = cards,
                        failedSources = failed,
                        aiAssisted = aiAssisted,
                        searchNote = finalNote,
                        skippedSources = skippedSourcesNotes(),
                        error = null
                    )
                },
                onFailure = { e ->
                    _state.value = _state.value.copy(
                        searching = false, results = emptyList(),
                        error = "搜索失败：${e.message ?: "未知错误"}",
                        searchNote = null, skippedSources = skippedSourcesNotes()
                    )
                }
            )
        }
    }

    /**
     * 进入发现页、还没有关键词时预取推荐流。
     *
     * 用 [RecommendationSeeds] 里随机抽的几条片名各跑一次跨源搜索再合并，所以卡片上的封面、年份、「N 个源」都是真数据。
     * 种子池刻意与「热门搜索」那 6 条分开，否则这一层只是把热搜又渲染一遍。
     * 订阅源多半有反爬/风控，这里按「尽量少打源」设计：
     *  ① 推荐流落盘缓存 12 小时，TTL 内且种子池没换过时直接读盘、零网络；
     *  ② 上次拉空后的 30 分钟内不再重试（不然每次切进发现页都重打一遍）；
     *  ③ 只搜已缓存搜索规则的源，不替用户对没探测过的站跑探测；
     *  ④ 关键词随机抽取、之间留 1–2 秒随机间隔，不打固定节奏的批量请求。
     * 刻意不挂 AI 兜底：推荐是锦上添花，不值得为它花模型额度；用户主动搜索时才走兜底。
     */
    fun loadRecommendations() {
        val sources = AppContainer.sourceStore.sources()
        val prefetchable = sources.count { it.enabled && it.normalizedBase.isNotBlank() && it.searchRule != null }
        if (!RecommendationRules.shouldPrefetch(prefetchable)) {
            recommendJob?.cancel()
            _state.value = _state.value.copy(
                recommendations = emptyList(), recommendationsLoading = false,
                noEnabledSources = sources.none { it.enabled }
            )
            return
        }
        _state.value = _state.value.copy(noEnabledSources = false)
        if (_state.value.recommendationsLoading || _state.value.recommendations.isNotEmpty()) return
        recommendJob = viewModelScope.launch {
            val seedStamp = RecommendationSeeds.fingerprint()
            // ① 先读盘：TTL 内、且是同一批种子取来的缓存直接复用，不碰任何订阅源。
            val cached = withContext(Dispatchers.IO) {
                AppContainer.recommendationStore.cached(System.currentTimeMillis(), seedStamp) { id ->
                    sources.firstOrNull { it.id == id }
                }
            }
            if (cached != null) {
                // 缓存可能是旧版本存的（那时还没有内容筛选），读盘后再过一遍筛选层，
                // 免得「拦了新搜索、旧卡片照旧显示」。
                val usable = cached.filter { card -> card.hits.any { !ContentFilter.blocked(it) } }
                _state.value = _state.value.copy(recommendations = usable, recommendationsLoading = false)
                return@launch
            }
            // ② 上次拉空且还在冷却期（种子池没换过）：这次不重试。
            val cooling = withContext(Dispatchers.IO) {
                AppContainer.recommendationStore.inEmptyCooldown(System.currentTimeMillis(), seedStamp)
            }
            if (cooling) return@launch
            _state.value = _state.value.copy(recommendationsLoading = true)
            val groups = withContext(Dispatchers.IO) {
                RecommendationSeeds.prefetch().mapIndexed { index, keyword ->
                    // ④ 关键词之间留随机间隔，把批量请求拆散。
                    if (index > 0) delay(1_000L + Random.nextLong(1_000L))
                    runCatching {
                        // 推荐流同样过一遍内容红线：成人源往往就是在这里被反复打到的
                        // （种子是片名，成人源照样召回成人条目），拦完顺手把源下线。
                        val hits = AppContainer.searchEngine.search(keyword, requireRule = true).hits
                        AppContainer.sourceContentGuard.review(hits)
                        VodAggregator.aggregate(hits)
                    }.getOrDefault(emptyList())
                }
            }
            val cards = RecommendationRules.merge(groups)
            withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                if (cards.isEmpty()) AppContainer.recommendationStore.markEmptyAttempt(now, seedStamp)
                else AppContainer.recommendationStore.save(cards, now, seedStamp)
            }
            _state.value = _state.value.copy(
                recommendations = cards,
                recommendationsLoading = false
            )
        }
    }

    /**
     * 本次搜索被跳过的源：站方封锁的给 `witzsb.com 站方封锁，无法访问`，
     * Cloudflare 挑战失败冷却中的给 `booksru.net 需要验证，暂时跳过`，
     * 健康度阶梯冷却的给 `x.com 网络异常（连续失败 N 次），暂时跳过`——
     * 缺这一条时全部源冷却，界面只剩一句「没搜到」，用户看不出源被跳过了。
     * 只汇报启用中的源，未启用的不打扰用户。
     */
    private fun skippedSourcesNotes(): List<String> {
        val now = System.currentTimeMillis()
        return AppContainer.sourceStore.sources()
            .filter { it.enabled }
            .mapNotNull { source ->
                val health = AppContainer.sourceStore.health(source.id)
                val reason = AppContainer.sourceStatusStore.skipReason(source, now)
                    ?: if (SourceHealthPolicy.isCoolingDown(health, now))
                        "网络异常（连续失败 ${health.consecutiveFailures} 次），暂时跳过" else null
                reason?.let { "${SourceStatusRules.hostOf(source.normalizedBase)} $it" }
            }
            .distinct()
    }

    fun removeHistory(keyword: String) {
        _state.value = _state.value.copy(history = AppContainer.searchHistory.remove(keyword))
    }

    fun clearHistory() {
        AppContainer.searchHistory.clear()
        _state.value = _state.value.copy(history = emptyList())
    }
}

// ==================== 选集面板 ====================

data class EpisodeSheetUiState(
    val loading: Boolean = false,
    /** 老数据没有详情页，正在按剧名兜底定位来源（「查找来源…」）。 */
    val locating: Boolean = false,
    val title: String = "",
    val episodes: List<EpisodeLink> = emptyList(),
    val statuses: Map<Int, DownloadTaskState> = emptyMap(),
    /** 这部剧上次播到第几集（0 = 没有记录），播放模式显示「继续上次播放」。 */
    val resumeEpisode: Int = 0,
    /** 正在播的这一集（0 = 播放页之外打开面板，没有「正在播」）。播放模式用它高亮当前集。 */
    val playingEpisode: Int = 0,
    /** 正在解析播放地址的集号（null = 没有），播放模式该格显示转圈。 */
    val resolvingEpisode: Int? = null,
    val notice: String? = null,
    val error: String? = null
)

/**
 * 选集面板的三种打开方式（对应三种取数路径）：
 *  - MacCMS 在线结果：线路即集数，播放/下载都不再解析，直接用线路地址；
 *  - HTML 在线结果：先抓详情页拿集数，播放/下载前逐集解析真实地址；
 *  - 离线剧「继续下载」：先定位（老数据兜底搜索）详情页，再走 HTML 路径。
 */
class EpisodeSheetViewModel : ViewModel() {

    private val _state = MutableStateFlow(EpisodeSheetUiState())
    val state: StateFlow<EpisodeSheetUiState> = _state.asStateFlow()

    /** MacCMS 直链模式：非空表示线路地址可直接播放/入队。 */
    private var directSource: OnlineVideoSource? = null
    private var directLines: List<VodPlayLine> = emptyList()
    /** 详情页模式：抓集数与占位解析都要源与详情页地址。 */
    private var pageSource: OnlineVideoSource? = null
    private var pageDetailUrl: String = ""
    /** 这部剧的海报 URL（搜索结果或详情页提取）：下载记录落库时带上，「已下载」卡才有图。 */
    private var sheetCover: String = ""
    /** 上映年份（搜索结果里带就带上）：电影改名要拼「片名 (年份)」。 */
    private var sheetYear: String = ""

    /**
     * 在线搜索结果卡：有线路走直链，否则抓第一个详情页。
     * 传 [pinnedHit] 就只用这一个源（结果卡上点来源圆点时），其它源不参与装载。
     */
    fun load(vod: AggregatedVod, pinnedHit: SourceHit? = null) {
        sheetCover = vod.pic
        sheetYear = vod.year
        if (vod.pic.isNotBlank()) {
            // 搜索结果带图：顺手把「最近浏览」里同名作品的空封面补上。
            AppContainer.playbackProgress.patchRecentCover(vod.name, vod.pic)
            // 回填要读写下载库文件，挪到 IO 线程，别卡面板打开。
            viewModelScope.launch(Dispatchers.IO) {
                OfflineDownloadManager.backfillCover(AppContainer.appContext, vod.name, vod.pic)
            }
        }
        // 钉了源就只看这一条：带线路走直链，没线路就落到下面抓它自己的详情页
        val hit = pinnedHit ?: vod.hits.firstOrNull { it.item.playGroups.isNotEmpty() }
        if (hit != null && hit.item.playGroups.isNotEmpty()) {
            val group = hit.item.playGroups.first()
            directSource = hit.source
            directLines = group.lines
            pageSource = null
            pageDetailUrl = ""
            val episodes = group.lines.mapIndexed { offset, line -> EpisodeLink(offset + 1, line.name, line.url) }
            _state.value = EpisodeSheetUiState(
                title = vod.name,
                episodes = episodes,
                statuses = OfflineLibrary.episodeStatuses(OfflineDownloadManager.downloads.value, vod.name),
                // 拿到总集数后顺手校验历史值；超过集数的脏数据按 0 处理。
                resumeEpisode = AppContainer.playbackProgress.validatedLastEpisodeOf(
                    vod.name, episodes.maxOfOrNull { it.index } ?: 0
                )
            )
            return
        }
        val detailUrl = pinnedHit?.detailUrl?.takeIf { it.isNotBlank() } ?: vod.detailUrls.firstOrNull()
        if (detailUrl == null) {
            _state.value = EpisodeSheetUiState(
                title = vod.name,
                error = if (pinnedHit != null)
                    "「${pinnedHit.source.name.ifBlank { pinnedHit.source.id }}」这个源既没有线路也没有详情页，换一个源试试"
                else "这个结果没有可播线路，也没有详情页，换一个源试试"
            )
            return
        }
        loadDetail(vod.name, detailUrl, pinnedHit?.source ?: vod.hits.first().source)
    }

    /**
     * 结果卡上点来源圆点：按这一个源装载，拿到集数就把整部入队，不打开面板。
     * 走的是面板里同一条下载链路（直链入队 / 详情页占位解析入队），
     * [onNotice] 回的就是下载那边原有的反馈文案。
     */
    fun enqueueWhole(vod: AggregatedVod, hit: SourceHit, onNotice: (String) -> Unit) {
        load(vod, hit)
        viewModelScope.launch {
            val settled = state.first { !it.loading && (it.episodes.isNotEmpty() || it.error != null) }
            if (settled.episodes.isEmpty()) {
                onNotice(settled.error ?: "这个源没抓到集数，换一个源试试")
                return@launch
            }
            download(vod.name, settled.episodes.map { it.index }.toSet())
            onNotice(_state.value.notice ?: "已提交 ${settled.episodes.size} 集下载")
        }
    }

    /** 离线剧「继续下载」：先定位详情页（老数据按剧名+站点兜底搜索），再抓集数。 */
    fun loadForSeries(series: DownloadedSeries) {
        sheetCover = series.cover
        sheetYear = ""
        val target = ContinueDownloadRules.targetOf(series)
        if (target == null) {
            _state.value = EpisodeSheetUiState(title = series.title, error = ContinueDownloadRules.NO_SOURCE)
            return
        }
        _state.value = EpisodeSheetUiState(
            title = series.title,
            locating = ContinueDownloadRules.needsLookup(target.detailUrl)
        )
        viewModelScope.launch {
            var detailUrl = target.detailUrl.trim()
            var source = ContinueDownloadRules.sourceOf(target)
            if (detailUrl.isEmpty()) {
                val located = runCatching {
                    withContext(Dispatchers.IO) {
                        ContinueSourceLocator.locate(
                            target = target,
                            transport = defaultSearchTransport(),
                            extraSources = AppContainer.sourceStore.sources(),
                            skipReason = { AppContainer.sourceStatusStore.skipReason(it) }
                        )
                    }
                }.getOrNull()
                if (located == null || located.detailUrl.isBlank()) {
                    _state.value = _state.value.copy(
                        locating = false,
                        error = ContinueDownloadRules.lookupMessage(false)
                    )
                    return@launch
                }
                detailUrl = located.detailUrl
                val base = ContinueSourceLocator.baseUrlOf(located.baseUrl.ifBlank { located.sourceName })
                source = OnlineVideoSource(
                    id = "continue-lookup",
                    name = located.sourceName,
                    base = base,
                    referer = base.takeIf { it.isNotBlank() }?.let { "$it/" }.orEmpty(),
                    type = if (target.isAudio) SourceType.AUDIO else SourceType.VIDEO
                )
                // 定位成功即回写这部剧的所有条目，下次点开就不用再搜了。
                OfflineDownloadManager.backfillDetailUrl(AppContainer.appContext, series.title, detailUrl, located.sourceName)
            }
            loadDetail(series.title, detailUrl, source)
        }
    }

    private fun loadDetail(title: String, detailUrl: String, source: OnlineVideoSource) {
        directSource = null
        directLines = emptyList()
        pageSource = source
        pageDetailUrl = detailUrl
        _state.value = EpisodeSheetUiState(title = title, loading = true)
        viewModelScope.launch {
            val ai = AppContainer.aiClientOrNull()
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    SubscriptionPipeline.fetchEpisodesWithFallback(detailUrl, title, source, defaultPageFetcher(), ai)
                }
            }
            result.fold(
                onSuccess = { fetched ->
                    val list = fetched.episodes
                    if (list.isEmpty()) {
                        _state.value = EpisodeSheetUiState(title = title, error = ContinueDownloadRules.FETCH_EMPTY)
                    } else {
                        _state.value = EpisodeSheetUiState(
                            title = title,
                            episodes = list,
                            statuses = OfflineLibrary.episodeStatuses(OfflineDownloadManager.downloads.value, title),
                            resumeEpisode = AppContainer.playbackProgress.validatedLastEpisodeOf(
                                title, list.maxOfOrNull { it.index } ?: 0
                            ),
                            notice = if (fetched.aiAssisted) "AI 智能解析出的集数，个别集可能不准" else null
                        )
                        // 详情页顺带提取主海报：给下载记录与「最近浏览」补图（部分源搜索结果本身没图）。
                        // 复用抓集数那份 HTML，不再二次抓同一页。
                        if (sheetCover.isBlank()) {
                            val poster = fetched.page?.let { PosterFinder.find(it.body, it.url) }.orEmpty()
                            if (poster.isNotBlank()) {
                                sheetCover = poster
                                AppContainer.playbackProgress.patchRecentCover(title, poster)
                                launch(Dispatchers.IO) {
                                    OfflineDownloadManager.backfillCover(AppContainer.appContext, title, poster)
                                }
                            }
                        }
                    }
                },
                onFailure = { e ->
                    _state.value = EpisodeSheetUiState(title = title, error = "抓集数失败：${e.message ?: "网络异常"}")
                }
            )
        }
    }

    /** 播放一集：已下载的直接离线播（只读缓存，不再回网络）；否则直链模式同步出条目、详情页模式先解析（失败回调 null）。 */
    fun play(title: String, episode: EpisodeLink, onResult: (MediaEntry?) -> Unit) {
        // 记「这部剧上次播到第几集」，下次进播放面板给「继续上次播放」；同时记住总集数供越界校验。
        AppContainer.playbackProgress.saveLastEpisode(title, episode.index, knownEpisodeTotal())
        // 点完先把手里这一集标成当前集：面板还开着的一瞬（解析、起播）高亮就跟着走，不等播放页刷新
        _state.value = _state.value.copy(resumeEpisode = episode.index, playingEpisode = episode.index)
        // 已下载的集优先离线播：同一部剧同一集只播一次，不再回网络解析起播。
        OfflineLibrary.downloadedEpisode(
            OfflineDownloadManager.downloads.value, title, episode.index, episode.name
        )?.let { onResult(it.mediaEntry()); return }
        val source = directSource
        if (source != null) {
            val line = directLines.getOrNull(episode.index - 1)
            onResult(line?.let { onlineStreamEntry(source, it, title, episode.index) })
            return
        }
        _state.value = _state.value.copy(resolvingEpisode = episode.index)
        viewModelScope.launch {
            val stream = runCatching {
                withContext(Dispatchers.IO) { SubscriptionPipeline.resolveStream(episode.url) }
            }.getOrNull()
            _state.value = _state.value.copy(resolvingEpisode = null)
            onResult(stream?.let { networkStreamEntry(it, title, episode.index) })
        }
    }

    /** 当前面板已知的最大集号；没有集数时返回 0（不写总集数）。 */
    private fun knownEpisodeTotal(): Int =
        _state.value.episodes.maxOfOrNull { it.index } ?: 0

    /** 确认范围下载：直链模式直接入队；详情页模式落「获取地址中」占位、后台逐集解析。 */
    fun download(title: String, selected: Set<Int>) {
        val statuses = OfflineLibrary.episodeStatuses(OfflineDownloadManager.downloads.value, title)
        val partition = EpisodeDownloadRules.partition(selected, statuses)
        if (partition.addable.isEmpty()) {
            _state.value = _state.value.copy(notice = partition.hints.firstOrNull() ?: "所选的集都已在下载体系里")
            return
        }
        val source = directSource
        if (source != null) {
            var started = 0
            var duplicates = 0
            partition.addable.sorted().forEach { index ->
                val line = directLines.getOrNull(index - 1) ?: return@forEach
                val episode = EpisodeLink(index, line.name, line.url)
                val item = SubscriptionPipeline.offlineItemForEpisode(
                    title, source, episode, onlineStream(source, line, title),
                    totalEpisodes = directLines.size, cover = sheetCover, year = sheetYear
                )
                when (OfflineDownloadManager.enqueue(AppContainer.appContext, item)) {
                    EnqueueResult.STARTED, EnqueueResult.WAITING_NETWORK -> started++
                    EnqueueResult.DUPLICATE -> duplicates++
                    else -> Unit
                }
            }
            _state.value = _state.value.copy(
                notice = "已提交 $started 集下载" +
                    if (duplicates > 0) "；$duplicates 集已在下载体系" else "",
                statuses = statuses + partition.addable.associateWith { DownloadTaskState.QUEUED }
            )
            return
        }
        val page = pageSource ?: return
        val count = SubscriptionPipeline.enqueueRangeResolving(
            AppContainer.appContext, title, page, pageDetailUrl, partition.addable.sorted(),
            cover = sheetCover, ai = AppContainer.aiClientOrNull()
        )
        _state.value = _state.value.copy(
            notice = "已提交 $count 集，正在获取下载地址" +
                if (partition.skipped.isNotEmpty()) "；跳过 ${partition.skipped.size} 集（已在下载体系）" else "",
            statuses = statuses + partition.addable.associateWith { DownloadTaskState.RESOLVING }
        )
    }

    /** 刷新每集下载状态（下载推进后角标跟着变）。 */
    fun refreshStatuses(title: String) {
        if (_state.value.episodes.isEmpty()) return
        _state.value = _state.value.copy(
            statuses = OfflineLibrary.episodeStatuses(OfflineDownloadManager.downloads.value, title)
        )
    }

    fun consumeNotice() {
        _state.value = _state.value.copy(notice = null)
    }
}

// ==================== 下载管理 ====================

class DownloadsViewModel(app: Application) : AndroidViewModel(app) {

    val downloads: StateFlow<List<OfflineDownload>> = OfflineDownloadManager.downloads
    val pendingRemoval: StateFlow<Set<String>> = OfflineDownloadManager.pendingRemoval
    /** 缓存占用由后台统计后发布，界面不再在主线程遍历下载目录。 */
    val cacheSizeText: StateFlow<String> = OfflineDownloadManager.cacheSizeTextFlow
    /** 下载页专用：总数拆成「下载 X · 播放缓存 Y」。 */
    val cacheBreakdownText: StateFlow<String> = OfflineDownloadManager.cacheBreakdownFlow

    private val _allowMobileData = MutableStateFlow(AppContainer.downloadPrefs.allowMobileData())
    val allowMobileData: StateFlow<Boolean> = _allowMobileData.asStateFlow()

    private val _tidyNaming = MutableStateFlow(AppContainer.downloadPrefs.tidyNaming())
    val tidyNaming: StateFlow<Boolean> = _tidyNaming.asStateFlow()

    private val _downloadPace = MutableStateFlow(AppContainer.downloadPrefs.downloadPace())
    val downloadPace: StateFlow<String> = _downloadPace.asStateFlow()

    /** 下载收尾整理名字的结果：界面据此给一条能撤销的反馈。 */
    val namingTidy: SharedFlow<OfflineDownloadManager.NamingTidyResult> = OfflineDownloadManager.namingTidyFlow

    private var pollJob: Job? = null

    /** 进度轮询：800ms 刷一次 DownloadManager 快照（进度条、状态角标都靠它推进）。 */
    fun startPolling() {
        if (pollJob != null) return
        pollJob = viewModelScope.launch {
            while (true) {
                OfflineDownloadManager.refresh()
                // TTL 内部去重：这里每 800ms 调一次也只在到期后真遍历文件树。
                OfflineDownloadManager.refreshCacheSpace(AppContainer.appContext)
                delay(800)
            }
        }
    }

    fun pause(id: String) = OfflineDownloadManager.pause(AppContainer.appContext, id)
    fun resume(id: String) = OfflineDownloadManager.resume(AppContainer.appContext, id)

    /** 应用回到前台：按当前网络重估下载闸门（WiFi 恢复后自动续传）。 */
    fun onAppForeground() = OfflineDownloadManager.onAppForeground(AppContainer.appContext)

    /** 失败任务重试：「获取地址失败」的占位任务没有 Media3 记录，走重新解析；其余走 DownloadManager 重入队。 */
    fun retry(task: OfflineDownload) {
        if (task.failure == OfflineFailureReason.RESOLVE_FAILED) {
            SubscriptionPipeline.reResolve(AppContainer.appContext, task.item)
        } else {
            OfflineDownloadManager.retry(AppContainer.appContext, task.item.id)
        }
    }

    /** 批量暂停：只碰状态允许 PAUSE 的任务（排队 / 下载中）。 */
    fun pauseAll() = batchTargets(OfflineAction.PAUSE).forEach { pause(it) }

    /** 批量开始：碰已暂停 / 等待网络 / 等待 WiFi；仍走网络闸门，不允许的网络下不会硬下载。 */
    fun resumeAll() = batchTargets(OfflineAction.RESUME).forEach { resume(it) }

    /** 批量重试：全部失败任务重新入队；「获取地址失败」占位走重新解析，与单条重试同路径。 */
    fun retryAll() = activeTasks().filter { it.state == DownloadTaskState.FAILED }.forEach { retry(it) }

    private fun batchTargets(action: OfflineAction) =
        OfflineDownloadRules.batchTargets(activeTasks(), action)

    /** 批量动作跳过正在删除中的任务（5 秒撤销窗口内它们还会出现在快照里）。 */
    private fun activeTasks() = downloads.value.filter { it.item.id !in pendingRemoval.value }

    fun remove(id: String) = OfflineDownloadManager.removeWithUndo(AppContainer.appContext, id)
    fun undoRemove(id: String) = OfflineDownloadManager.undoRemove(id)

    /** 按剧整体删除（确认对话框之后调用）：逐条立即删除，不走单集那 5 秒撤销窗口。 */
    fun removeBatch(ids: List<String>) = ids.forEach { OfflineDownloadManager.remove(AppContainer.appContext, it) }

    private val _playbackCacheText = MutableStateFlow("")
    val playbackCacheText: StateFlow<String> = _playbackCacheText.asStateFlow()

    /** 刷新播放缓存占用文案（进设置页、清理后各刷一次）。 */
    fun refreshPlaybackCacheSize() {
        viewModelScope.launch {
            _playbackCacheText.value = withContext(Dispatchers.IO) {
                OfflineDownloadRules.formatBytes(OfflineDownloadManager.playbackCacheBytes(AppContainer.appContext))
            }
        }
    }

    fun clearPlaybackCache() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { OfflineDownloadManager.clearPlaybackCache(AppContainer.appContext) }
            refreshPlaybackCacheSize()
        }
    }

    fun setAllowMobileData(value: Boolean) {
        AppContainer.downloadPrefs.setAllowMobileData(value)
        _allowMobileData.value = value
        OfflineDownloadManager.onNetworkPreferenceChanged()
    }

    fun setTidyNaming(value: Boolean) {
        AppContainer.downloadPrefs.setTidyNaming(value)
        _tidyNaming.value = value
    }

    fun setDownloadPace(value: String) {
        AppContainer.downloadPrefs.setDownloadPace(value)
        _downloadPace.value = value
        OfflineDownloadManager.onPaceChanged()
    }

    /** 撤销一整批改名（名字与集号进度都还原），返回还原条数。 */
    fun undoNamingTidy(batchId: String): Int = OfflineDownloadManager.undoNamingTidy(batchId)
}

// ==================== 首页（离线库） ====================

data class HomeUiState(
    val series: List<DownloadedSeries> = emptyList(),
    val lastSeriesTitle: String? = null,
    val cacheSizeText: String = "",
    /** 播过一集就进这里；首页大卡「正在播放」取第一条，下方右栏整列展示。 */
    val recent: List<RecentPlay> = emptyList()
)

class HomeViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = _state.asStateFlow()

    private var pollJob: Job? = null

    init {
        publish()
        backfillMissingCovers()
        backfillMissingBlurbs()
    }

    /** 老下载记录的简介自愈：blurb 为空但存了详情页地址的，后台抓简介回填（每次启动最多 5 部）。 */
    private fun backfillMissingBlurbs() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { OfflineDownloadManager.backfillMissingBlurbs(AppContainer.appContext) }
            publish()
        }
    }

    /**
     * 缺海报的下载记录自愈：先问海报元数据源（缓存里有就零网络，没有最多 5 秒），
     * 元数据那边认不出才回退抓详情页的原站图。每次启动最多 5 部。
     *
     * 只有「有详情页地址」或「元数据源开着」的条目才值得试，两头都没有的跳过，
     * 免得每次启动都空跑一轮。
     */
    private fun backfillMissingCovers() {
        viewModelScope.launch {
            val metadataOn = AppContainer.posterMetadata.enabled()
            val targets = _state.value.series
                .filter { it.cover.isBlank() && (it.sourceItem?.detailUrl?.isNotBlank() == true || metadataOn) }
                .take(5)
            for (series in targets) {
                val detailUrl = series.sourceItem?.detailUrl?.trim().orEmpty()
                var poster = AppContainer.posterMetadata.poster(series.title, series.sourceItem?.year.orEmpty())
                if (poster.isBlank() && detailUrl.isNotBlank()) {
                    // 带来源请求头里的 Referer：不少站点无 Referer 直接 403，自愈永远抓不到。
                    val referer = series.sourceItem?.headers?.get("Referer")?.takeIf { it.isNotBlank() }
                    poster = runCatching {
                        withContext(Dispatchers.IO) { SubscriptionPipeline.fetchPoster(detailUrl, referer) }
                    }.getOrNull().orEmpty()
                }
                if (poster.isNotBlank()) {
                    withContext(Dispatchers.IO) {
                        OfflineDownloadManager.backfillCover(AppContainer.appContext, series.title, poster)
                    }
                    publish()
                }
            }
        }
    }

    /** 下载进度轮询：800ms 刷一次 DownloadManager 快照（进度条、状态角标都靠它推进）。 */
    fun startPolling() {
        if (pollJob != null) return
        pollJob = viewModelScope.launch {
            while (true) {
                OfflineDownloadManager.refresh()
                publish()
                delay(800)
            }
        }
    }

    private fun publish() {
        val episodes = OfflineLibrary.episodes(OfflineDownloadManager.downloads.value)
        val series = OfflineLibrary.groupByTitle(episodes)
        val store = AppContainer.playbackProgress
        // 集号记录被覆盖成 1 的剧，按断点校正：只在记录 ≤1 时触发，正常进度不会被改。
        store.repairEpisodeFromPositions(series)
        _state.value = HomeUiState(
            series = series,
            lastSeriesTitle = store.lastSeriesTitle(),
            cacheSizeText = OfflineDownloadManager.cacheSizeText(AppContainer.appContext),
            // 首页每次发布都重新读集号；离线剧知道自己总集数时顺手校验（只掩蔽读取，不改盘上原值）。
            recent = store.recentPlays().map { play ->
                val total = series.firstOrNull { OfflineLibrary.sameTitle(it.title, play.title) }
                    ?.totalEpisodes ?: 0
                play.copy(
                    lastEpisode = if (total > 0) store.validatedLastEpisodeOf(play.title, total)
                    else store.lastEpisodeOf(play.title)
                )
            }
        )
    }

    /** 清除「最近浏览」：只清浏览记录列表，清完立刻重新发布首页状态。 */
    fun clearRecent() {
        AppContainer.playbackProgress.clearRecentPlays()
        publish()
    }

    /**
     * 首页「正在播放」的在线续播：凭上次记录的播放页地址重新解析流。
     * 解析结果通过回调返回（null = 解析失败，界面提示换一集/换个源）。
     */
    fun resolveRecent(play: RecentPlay, onResult: (MediaEntry?) -> Unit) {
        if (play.playUrl.isBlank()) { onResult(null); return }
        viewModelScope.launch {
            val stream = runCatching {
                withContext(Dispatchers.IO) { SubscriptionPipeline.resolveStream(play.playUrl) }
            }.getOrNull()
            // 续播的就是记录里那一集：把剧名与集号一起带入，播放页起播后可原样写回。
            onResult(stream?.let {
                networkStreamEntry(it, play.title, play.lastEpisode.takeIf { n -> n > 0 })
            })
        }
    }

    /**
     * 首页大卡点主体：优先吃 [recentVodCache] 缓存（首页加载时已预取），秒开进详情；
     * 缓存没有才后台按剧名搜索（原标题搜不到就逐级换更短的关键词）。
     * 回调返回最匹配的结果卡；null = 哪一级都没搜到，界面留在首页提示（不跳发现页）。
     */
    fun findRecentVod(title: String, onResult: (AggregatedVod?) -> Unit) {
        cachedRecentVod(title)?.let { onResult(it); return }
        searchRecentVod(title) { cards ->
            onResult(cacheRecentVod(title, cards))
        }
    }

    /**
     * 最近观看的作品卡缓存：标题（归一化）→ 聚合卡。
     * 首页一有「最近浏览」就后台预取（[prefetchRecentVods]），点大卡时不再等搜索、不弹提示。
     */
    private val recentVodCache = java.util.concurrent.ConcurrentHashMap<String, AggregatedVod>()

    private fun cachedRecentVod(title: String): AggregatedVod? =
        recentVodCache[MediaTitle.normalize(title)]

    private fun cacheRecentVod(title: String, cards: List<AggregatedVod>): AggregatedVod? {
        val vod = RecentPlayLog.matchCard(cards, title)
        if (vod != null) recentVodCache[MediaTitle.normalize(title)] = vod
        return vod
    }

    /** 静默预热：对最近观看逐条后台搜索入缓存，无任何界面反馈；已缓存的跳过。 */
    fun prefetchRecentVods(recent: List<RecentPlay>) {
        recent.forEach { play ->
            if (cachedRecentVod(play.title) == null) {
                searchRecentVod(play.title) { cards -> cacheRecentVod(play.title, cards) }
            }
        }
    }

    /** 大卡续播兜底的结果：定位到的作品卡、目标集的可播条目、该集播放页地址（直链模式为空）。 */
    data class RecentResume(val vod: AggregatedVod, val entry: MediaEntry, val playUrl: String)

    /**
     * 首页大卡在线续播兜底：没记到播放页地址（或解析失败）时，凭缓存/搜索定位作品，
     * 找到上次看的那一集（没记录就第一集），解析出流后回调；顺带回写「上次播到第几集」。
     */
    fun resumeRecentBySearch(play: RecentPlay, onResult: (RecentResume?) -> Unit) {
        cachedRecentVod(play.title)?.let { resumeFromVod(play, it, onResult); return }
        searchRecentVod(play.title) { cards ->
            val vod = cacheRecentVod(play.title, cards)
            if (vod == null) onResult(null) else resumeFromVod(play, vod, onResult)
        }
    }

    /** 已拿到作品卡后的续播解析：MacCMS 直链直接取对应线路；详情页模式抓集数→解析目标集。 */
    private fun resumeFromVod(play: RecentPlay, vod: AggregatedVod, onResult: (RecentResume?) -> Unit) {
        run {
            // MacCMS 直链：线路即集数，不用解析，直接取对应线路。
            val direct = vod.hits.firstOrNull { it.item.playGroups.isNotEmpty() }
            if (direct != null) {
                val lines = direct.item.playGroups.first().lines
                // 只按记录自身已知的总集数校验，不用源上的线路数：源经常比离线进度短，
                // 拿小的数校验会把有效记录判成 0，从第 1 集起播再回写 1，真进度就永久没了。
                // 目标集超出源线路数时落到最后一条线路（源上最新一集），不从头看。
                val target = AppContainer.playbackProgress.lastEpisodeOf(play.title)
                val lineIndex = when {
                    target in 1..lines.size -> target - 1
                    target > lines.size -> lines.size - 1
                    else -> 0
                }
                val line = lines.getOrNull(lineIndex) ?: return@run
                onResult(RecentResume(
                    vod,
                    onlineStreamEntry(direct.source, line, vod.name, lineIndex + 1),
                    ""
                ))
                return@run
            }
            // 详情页模式：抓集数 → 取目标集 → 解析真实地址。
            val detailUrl = vod.detailUrls.firstOrNull()
            val source = vod.hits.firstOrNull()?.source
            if (detailUrl == null || source == null) { onResult(null); return@run }
            viewModelScope.launch {
                val resume = runCatching {
                    withContext(Dispatchers.IO) {
                        val fetched = SubscriptionPipeline.fetchEpisodesWithFallback(
                            detailUrl, vod.name, source, defaultPageFetcher(), AppContainer.aiClientOrNull()
                        )
                        val episodes = fetched.episodes
                        val total = episodes.maxOfOrNull { it.index } ?: 0
                        // 同上：源集数只用来兜底选集，不能拿来判记录越界。
                        val target = AppContainer.playbackProgress.lastEpisodeOf(play.title)
                        // 目标集在源上缺失：起播就近的更新一集（源集数常滞后于离线进度），不退回第 1 集。
                        val nearest = PlaybackProgressRules.resumeEpisodeOrNearest(episodes.map { it.index }, target)
                        val ep = nearest?.let { i -> episodes.firstOrNull { it.index == i } }
                            ?: return@withContext null
                        val matched = target in 1..total && ep.index == target
                        // 顺带给下载记录与「最近浏览」补海报（同一份页面 HTML，不二次抓取）。
                        fetched.page?.let { page ->
                            val poster = PosterFinder.find(page.body, page.url)
                            if (poster.isNotBlank()) {
                                AppContainer.playbackProgress.patchRecentCover(vod.name, poster)
                                OfflineDownloadManager.backfillCover(AppContainer.appContext, vod.name, poster)
                            }
                        }
                        val stream = SubscriptionPipeline.resolveStream(ep.url) ?: return@withContext null
                        // 目标集在源上找不到、起播就近集时不回写：别让兜底选集改写「上次看到第N集」。
                        if (matched || target == 0) {
                            AppContainer.playbackProgress.saveLastEpisode(vod.name, ep.index, total)
                        }
                        RecentResume(vod, networkStreamEntry(stream, vod.name, ep.index), ep.url)
                    }
                }.getOrNull()
                onResult(resume)
            }
        }
    }

    /**
     * 按 MediaTitle.searchKeys 的候选关键词逐级跨源搜索：优先取「结果里真有这部剧」的关键词
     * （剥掉「[全集]」等标记再比剧名）——带标记的关键词常在源上模糊命中无关作品，不能算命中；
     * 所有关键词都没有同名结果时，才退回第一个有结果的关键词兜底。
     */
    private fun searchRecentVod(title: String, onResult: (List<AggregatedVod>) -> Unit) {
        viewModelScope.launch {
            val cards = withContext(Dispatchers.IO) {
                var firstNonEmpty: List<AggregatedVod> = emptyList()
                for (keyword in MediaTitle.searchKeys(title)) {
                    val found = runCatching {
                        val hits = AppContainer.searchEngine.search(keyword).hits
                        AppContainer.sourceContentGuard.review(hits)
                        VodAggregator.aggregate(hits)
                    }.getOrDefault(emptyList())
                    if (found.isEmpty()) continue
                    if (RecentPlayLog.hasMatch(found, title)) return@withContext found
                    if (firstNonEmpty.isEmpty()) firstNonEmpty = found
                }
                firstNonEmpty
            }
            onResult(cards)
        }
    }
}

// ==================== 订阅源管理 ====================

data class SourceRowUi(
    val source: OnlineVideoSource,
    val healthy: Boolean,
    val healthText: String
)

/** AI 智能解析的设置回显（OpenAI 兼容接口；Key 明文存本地，界面已提示）。 */
data class AiSettingsUi(
    val enabled: Boolean = false,
    val apiKey: String = "",
    val model: String = AiSettingsStore.DEFAULT_MODEL,
    val baseUrl: String = AiSettingsStore.DEFAULT_BASE_URL
)

/** 「测试连接」按钮的在飞状态与结果文案（结果直接显示在 AI 卡里）。 */
data class AiTestUi(
    val running: Boolean = false,
    val ok: Boolean? = null,
    val message: String = ""
)

/** 一次探测的会话流：事件按到达顺序追加，结束后带结论。 */
data class ProbeSession(
    val sourceName: String,
    val events: List<ProbeEvent> = emptyList(),
    val done: Boolean = false,
    val success: Boolean = false,
    val conclusion: String = ""
)

data class SourcesUiState(
    val rows: List<SourceRowUi> = emptyList(),
    /** 正在探测的站点名（null 表示没有探测在跑）。 */
    val probing: String? = null,
    /** 当前/最近一次探测的会话流（UI 弹底部面板逐步展示）。 */
    val probeSession: ProbeSession? = null,
    val notice: String? = null,
    val ai: AiSettingsUi = AiSettingsUi(),
    /** AI 接口连通性测试的状态与结果。 */
    val aiTest: AiTestUi = AiTestUi(),
    /** 管理模式（长按源行进入）：显示勾选框，隐藏开关与恢复/重探按钮。 */
    val managing: Boolean = false,
    /** 管理模式下的勾选集合。 */
    val selection: SourceSelection = SourceSelection(),
    /** 统一海报源：总开关（默认开）与地址列表，设置页那张卡片用。 */
    val posterLookup: Boolean = true,
    val posterSources: List<PosterMetadataSource> = emptyList(),
    val catalogAutoSync: Boolean = true,
    val catalogSyncing: Boolean = false,
    val catalogCount: Int = 0,
    val catalogSyncMessage: String? = null
)

class SourcesViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(
        SourcesUiState(
            ai = AiSettingsUi(
                enabled = AppContainer.aiSettings.enabled(),
                apiKey = AppContainer.aiSettings.apiKey(),
                model = AppContainer.aiSettings.model(),
                baseUrl = AppContainer.aiSettings.baseUrl()
            ),
            catalogAutoSync = AppContainer.sourceCatalogSync.autoSyncEnabled(),
            catalogCount = AppContainer.sourceCatalogSync.bundledEntryCount()
        )
    )
    val state: StateFlow<SourcesUiState> = _state.asStateFlow()

    init { refresh() }

    /** 保存 AI 智能解析设置；关掉或 Key 留空时，探测和搜索都不会调模型。接口地址会被规范成完整补全 URL。 */
    fun saveAiSettings(enabled: Boolean, apiKey: String, model: String, baseUrl: String) {
        AppContainer.aiSettings.setEnabled(enabled)
        AppContainer.aiSettings.setApiKey(apiKey)
        AppContainer.aiSettings.setModel(model)
        AppContainer.aiSettings.setBaseUrl(baseUrl)
        _state.value = _state.value.copy(
            ai = AiSettingsUi(
                enabled = AppContainer.aiSettings.enabled(),
                apiKey = AppContainer.aiSettings.apiKey(),
                model = AppContainer.aiSettings.model(),
                baseUrl = AppContainer.aiSettings.baseUrl()
            ),
            // 换地址/换模型后旧测试结果就不作数了，清掉免得看着像「这个组合能通」。
            aiTest = AiTestUi(),
            notice = if (AppContainer.aiSettings.usable()) "AI 智能解析已开启" else "AI 智能解析未开启（需要填 API Key）"
        )
    }

    /**
     * 用当前已保存的接口地址 / Key / 模型发一条最小对话，验「地址 + Key + 模型名」通不通。
     *
     * 测的是**已保存**的配置：界面上草稿没点保存就不算数，避免「测的是 A、存的是 B」。
     */
    fun testAiConnection() {
        val endpoint = AppContainer.aiSettings.baseUrl()
        val model = AppContainer.aiSettings.model()
        val key = AppContainer.aiSettings.apiKey()
        _state.update { it.copy(aiTest = AiTestUi(running = true, message = "正在连接…")) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { LlmConnectionTest().run(endpoint, model, key) }
            _state.update {
                it.copy(aiTest = AiTestUi(running = false, ok = result.ok, message = result.message))
            }
        }
    }

    fun refresh() {
        val now = System.currentTimeMillis()
        _state.value = _state.value.copy(
            rows = AppContainer.sourceStore.sources().map { source ->
                val health = AppContainer.sourceStore.health(source.id)
                val tier = SourceHealthPolicy.tier(health, now)
                // 站方封锁 / Cloudflare 挑战失败冷却优先于普通的网络健康文案：
                // 前者是确定性结论，后者只是「最近连续失败」。
                val status = AppContainer.sourceStatusStore.effective(source.normalizedBase, now)
                val blocked = status.availability == SourceAvailability.BLOCKED
                val challengeFailed = status.availability == SourceAvailability.CHALLENGE_FAILED
                val cfNote = AppContainer.sourceStatusStore.noteFor(source.normalizedBase, now)
                SourceRowUi(
                    source = source,
                    healthy = tier == SourceCooldownTier.ACTIVE && !blocked && !challengeFailed,
                    healthText = when {
                        blocked -> SourceStatusRules.BLOCKED_REASON
                        challengeFailed -> SourceStatusRules.CHALLENGE_COOLDOWN_NOTE
                        !source.enabled && AppContainer.sourceContentStore.offlineReason(source.id) != null ->
                            "已停用 · 内容不适宜"
                        !source.enabled -> "已停用"
                        tier == SourceCooldownTier.LONG_TERM -> "长期不可用 · 连续失败 ${health.consecutiveFailures} 次"
                        SourceHealthPolicy.isCoolingDown(health, now) -> "网络异常 · 连续失败 ${health.consecutiveFailures} 次"
                        cfNote != null -> "已启用 · $cfNote"
                        health.lastSuccessAt > 0 -> "已启用 · 运行正常"
                        else -> "未检测"
                    }
                )
            },
            posterLookup = AppContainer.posterSources.enabled(),
            posterSources = AppContainer.posterSources.sources(),
            catalogAutoSync = AppContainer.sourceCatalogSync.autoSyncEnabled(),
            catalogCount = AppContainer.sourceCatalogSync.bundledEntryCount()
        )
    }

    fun setCatalogAutoSync(enabled: Boolean) {
        AppContainer.sourceCatalogSync.setAutoSyncEnabled(enabled)
        _state.value = _state.value.copy(catalogAutoSync = enabled)
        if (enabled) AppContainer.syncSourceCatalogIfDue()
    }

    fun syncSourceCatalog() {
        if (_state.value.catalogSyncing) return
        _state.value = _state.value.copy(catalogSyncing = true, catalogSyncMessage = "正在同步成功源清单…")
        viewModelScope.launch {
            runCatching { AppContainer.sourceCatalogSync.syncNow() }
                .onSuccess { result ->
                    refresh()
                    _state.value = _state.value.copy(
                        catalogSyncing = false,
                        // 海报源跟着同一份清单走，同步结果里一并说明，用户不用单独管它。
                        catalogSyncMessage = "${result.origin}已同步 ${result.total} 个成功源：新增 ${result.added}，更新 ${result.updated}" +
                            " · 海报源 ${result.posterTotal} 个"
                    )
                }
                .onFailure { error ->
                    _state.value = _state.value.copy(
                        catalogSyncing = false,
                        catalogSyncMessage = "同步失败：${error.message ?: "请稍后重试"}"
                    )
                }
        }
    }

    /** 统一海报源开关：关掉就完全沿用原站图，已缓存的海报照用。 */
    fun setPosterLookup(enabled: Boolean) {
        AppContainer.posterSources.setEnabled(enabled)
        refresh()
    }

    /**
     * 添加站点：只需要地址。后台自动探测搜索入口与连通性
     * （确定性候选失败后，配了 DeepSeek 就让它从页面提候选入口，再逐条实测），
     * 同时让 DeepSeek 从页面认站点名称（认不出退回页面标题，再退回域名）。
     * 探测不通过也会保存为未启用源，可稍后「重新探测」。
     *
     * 存下来的 base 一律是收敛后的站点根：用户粘播放页、列表页也能加成功，
     * 后续搜索拼 URL 才不会拼出 `…/20830.html/e/search/?keyboard=…` 这种地址。
     */
    fun add(address: String) {
        val raw = address.trim()
        if (raw.isBlank()) return
        val addressInfo = SourceAddressRules.analyze(raw)
        val base = addressInfo.siteBase
        val source = OnlineVideoSource(
            id = java.util.UUID.randomUUID().toString(),
            name = hostOf(base),
            base = base
        )
        // 站方全站封锁的站：只标记、不访问（连首页探测都不发）。
        val blocked = AppContainer.sourceStatusStore.effective(base)
            .takeIf { it.availability == SourceAvailability.BLOCKED }
        if (blocked != null) {
            AppContainer.sourceStore.save(source.copy(enabled = false))
            val host = SourceStatusRules.hostOf(base)
            _state.value = _state.value.copy(
                probing = null,
                probeSession = ProbeSession(
                    sourceName = source.name, done = true, success = false,
                    conclusion = "「$host」${blocked.reason}，本次没有访问站点，已存为未启用。"
                ),
                notice = "「$host」${blocked.reason}"
            )
            refresh()
            return
        }
        _state.value = _state.value.copy(
            probing = source.name,
            probeSession = ProbeSession(source.name)
        )
        viewModelScope.launch {
            val outcome = runCatching {
                withContext(Dispatchers.IO) {
                    // 探测用原始地址跑（粘的是哪一页就抓哪一页），落库用站点根。
                    SourceProber.probeWithAi(
                        source.copy(base = addressInfo.original),
                        defaultSearchTransport(),
                        AppContainer.aiClientOrNull()
                    ) { event -> appendProbeEvent(event) }
                }
            }.getOrNull()
            val finalName = resolveSiteName(addressInfo, outcome)
            if (finalName != source.name) {
                appendProbeEvent(ProbeEvent("站点名称认出来了：$finalName", ProbeStepStatus.OK))
                _state.update { it.copy(probeSession = it.probeSession?.copy(sourceName = finalName)) }
            }
            val finalSource = source.copy(name = finalName)
            val capability = outcome?.takeIf { it.success }?.let { search ->
                runCatching {
                    SourceCapabilityProbe.probe(
                        AppContainer.appContext, finalSource, search,
                        ai = AppContainer.aiClientOrNull(),
                        onEvent = ::appendProbeEvent
                    )
                }.getOrNull()
            }
            saveProbed(finalSource, outcome, addressInfo, isNew = true, capability = capability)
            refresh()
        }
    }

    /** 站点名称：DeepSeek 从页面认 → 页面 `<title>` 品牌段 → 域名。 */
    private fun resolveSiteName(addressInfo: SourceAddress, outcome: SourceProbeOutcome?): String {
        val evidence = outcome?.pages?.evidence().orEmpty()
        AppContainer.aiClientOrNull()?.suggestSiteName(addressInfo.original, evidence)?.let { return it }
        return SiteNameRules.titleFromHtml(evidence) ?: hostOf(addressInfo.siteBase)
    }

    /**
     * 重新探测一个已添加但还没有搜索规则的源（多半是当初探测失败被存成未启用的）。
     *
     * 老版本把用户粘的播放页原样存进了 base，这里顺手把它收敛成站点根，
     * 否则重新探测还是会在同一个坑里失败。
     */
    fun reprobe(id: String) {
        val stored = AppContainer.sourceStore.sources().firstOrNull { it.id == id } ?: return
        if (state.value.probing != null) return
        val addressInfo = SourceAddressRules.analyze(stored.base)
        val normalized = stored.copy(base = addressInfo.siteBase)
        // 站方封锁 / Cloudflare 挑战失败冷却中：本次不探测，把原因直接告诉用户。
        val skip = AppContainer.sourceStatusStore.skipReason(normalized.normalizedBase)
        if (skip != null) {
            val host = SourceStatusRules.hostOf(normalized.normalizedBase)
            _state.value = _state.value.copy(
                probing = null,
                probeSession = ProbeSession(
                    sourceName = stored.name, done = true, success = false,
                    conclusion = "本次不探测：$host $skip"
                ),
                notice = "「$host」$skip"
            )
            refresh()
            return
        }
        _state.value = _state.value.copy(
            probing = stored.name,
            probeSession = ProbeSession(stored.name)
        )
        viewModelScope.launch {
            val outcome = runCatching {
                withContext(Dispatchers.IO) {
                    SourceProber.probeWithAi(
                        stored.copy(base = addressInfo.original),
                        defaultSearchTransport(),
                        AppContainer.aiClientOrNull()
                    ) { event -> appendProbeEvent(event) }
                }
            }.getOrNull()
            val capability = outcome?.takeIf { it.success }?.let { search ->
                runCatching {
                    SourceCapabilityProbe.probe(
                        AppContainer.appContext, normalized, search,
                        ai = AppContainer.aiClientOrNull(),
                        onEvent = ::appendProbeEvent
                    )
                }.getOrNull()
            }
            saveProbed(normalized, outcome, addressInfo, isNew = false, capability = capability)
            refresh()
        }
    }

    /** 探测结论落库：成功存规则并启用；失败存成未启用源并给可读原因（新添加的照样入库，可稍后重探）。 */
    private fun saveProbed(
        source: OnlineVideoSource,
        outcome: SourceProbeOutcome?,
        addressInfo: SourceAddress,
        isNew: Boolean,
        capability: DownloadCapabilityResult? = null
    ) {
        if (outcome != null && outcome.success && outcome.rule != null) {
            AppContainer.sourceStore.save(source.copy(searchRule = outcome.rule, enabled = true))
            // 探测通过说明源此刻可用：连续失败计数与冷却不清掉，状态栏还是会挂着
            // 「长期不可用」，搜索也照旧按冷却跳过这个源。
            recover(source.id)
            val from = if (outcome.aiAssisted) "AI 提的入口，实测返回 ${outcome.itemCount} 条"
            else "试搜返回 ${outcome.itemCount} 条"
            val note = if (addressInfo.isSiteRoot) "" else "（已按站点根 ${addressInfo.siteBase} 保存）"
            val mediaNote = capability?.let {
                if (it.mediaReachable) "；媒体探查通过：${it.episodeCount} 集，${it.detail}"
                else "；媒体探查未通过：${it.detail.ifBlank { "没有取得可访问的媒体地址" }}"
            } ?: "；媒体探查未完成"
            _state.value = _state.value.copy(
                probing = null,
                probeSession = _state.value.probeSession?.copy(
                    done = true, success = true,
                    conclusion = "搜索入口探测通过，已启用「${source.name}」（${from}）$note$mediaNote"
                ),
                notice = "已探测到「${source.name}」的搜索入口（$from）$note"
            )
        } else {
            // 新添加的探测失败存为停用可稍后重探；已存在的源重探失败只说明这次没连上，
            // 不能因为一次网络抖动把用户开着的源关掉。
            AppContainer.sourceStore.save(if (isNew) source.copy(enabled = false) else source)
            val reason = outcome?.error ?: SourceProber.NO_ENTRY
            val conclusion = if (isNew) {
                "已添加「${source.name}」，但这次探测没通过：$reason 已存为未启用，可稍后点「重新探测」。"
            } else {
                "这次没探测通过：$reason（源设置保持不变）"
            }
            _state.value = _state.value.copy(
                probing = null,
                probeSession = _state.value.probeSession?.copy(
                    done = true, success = false,
                    conclusion = conclusion
                ),
                notice = "「${source.name}」$reason"
            )
        }
    }

    /** 会话流追加一步：结果事件顶掉最后一条「进行中」，其余按序追加。 */
    private fun appendProbeEvent(event: ProbeEvent) {
        _state.update { s ->
            val session = s.probeSession ?: return@update s
            val events = if (event.status != ProbeStepStatus.RUNNING &&
                session.events.lastOrNull()?.status == ProbeStepStatus.RUNNING
            ) session.events.dropLast(1) + event else session.events + event
            s.copy(probeSession = session.copy(events = events))
        }
    }

    /** 关掉探测会话流面板。 */
    fun dismissProbe() {
        _state.update { it.copy(probeSession = null) }
    }

    fun setEnabled(id: String, enabled: Boolean) {
        AppContainer.sourceStore.setEnabled(id, enabled)
        // 用户手动重新启用 = 给他一次重新证明的机会：清掉累计的拦截计数与下线标记，
        // 否则旧账会让他刚打开又被自动关掉。
        if (enabled) AppContainer.sourceContentStore.clear(id)
        refresh()
    }

    // 删除只走管理模式（长按源行进入 → 多选 → 删除选中 + 确认弹窗），
    // 不提供单行删除按钮——一键误删整个源太危险。

    /** 长按源行进入管理模式，并把这一行预先勾上。 */
    /** 从分组标题的「管理」入口进入多选模式：不预选任何源。 */
    fun enterManageMode() {
        _state.value = _state.value.copy(managing = true, selection = SourceSelection())
    }

    fun enterManage(id: String) {
        _state.value = _state.value.copy(
            managing = true,
            selection = _state.value.selection.toggle(id)
        )
    }

    fun exitManage() {
        _state.value = _state.value.copy(managing = false, selection = SourceSelection())
    }

    fun toggleSelect(id: String) {
        _state.value = _state.value.copy(selection = _state.value.selection.toggle(id))
    }

    fun toggleSelectAll() {
        val ids = _state.value.rows.map { it.source.id }
        _state.value = _state.value.copy(selection = _state.value.selection.toggleAll(ids))
    }

    /** 删除全部勾选项，退出管理模式并给条数提示。 */
    fun deleteSelected() {
        val ids = _state.value.selection.selected
        if (ids.isEmpty()) return
        ids.forEach { AppContainer.sourceStore.delete(it) }
        _state.value = _state.value.copy(managing = false, selection = SourceSelection())
        noticeDeletedSources(ids.size)
        refresh()
    }

    /** 删除完成后的提示文案（管理模式已退出，refresh 不会覆盖 notice）。 */
    private fun noticeDeletedSources(n: Int) {
        _state.value = _state.value.copy(notice = DestructiveCopy.deletedSourcesToast(n))
    }

    /** 冷却期手动恢复：连续失败计数与 Cloudflare 挑战冷却一起清掉（内置封锁仍不可恢复）。 */
    fun recover(id: String) {
        AppContainer.sourceStore.recover(id)
        AppContainer.sourceStore.sources().firstOrNull { it.id == id }?.let { source ->
            AppContainer.sourceStatusStore.clear(source.normalizedBase)
        }
        refresh()
    }

    fun consumeNotice() {
        _state.value = _state.value.copy(notice = null)
    }

    private fun hostOf(address: String): String =
        address.substringAfter("://").substringBefore('/').ifBlank { address }
}

// ==================== 播放器 ====================

/**
 * 播放队列的不可变快照。UI 只观察它，不再直接读取 ViewModel 的普通字段：
 * 普通 var 的变化不会触发 Compose 重组，切集后标题和「上一集/下一集」会停在旧状态。
 *
 * @param position 当前集在队列中的下标；没有有效条目时为 -1。
 */
data class PlayerCursor(
    val currentEntry: MediaEntry?,
    val hasPrev: Boolean,
    val hasNext: Boolean,
    val queueSize: Int,
    val position: Int
)

/**
 * 游标边界规则。抽成不依赖 Android / ExoPlayer 的纯函数，JVM 单测可直接覆盖所有边界。
 * 空队列下无论 index 取什么值，都不存在上一集/下一集。
 */
internal object PlayerCursorRules {

    fun hasPrev(index: Int, queueSize: Int): Boolean =
        index > 0 && index < queueSize

    fun hasNext(index: Int, queueSize: Int): Boolean =
        index >= 0 && index < queueSize - 1

    fun position(index: Int, queueSize: Int): Int =
        if (index in 0 until queueSize) index else -1

    fun cursor(index: Int, queue: List<MediaEntry>): PlayerCursor = PlayerCursor(
        currentEntry = queue.getOrNull(index),
        hasPrev = hasPrev(index, queue.size),
        hasNext = hasNext(index, queue.size),
        queueSize = queue.size,
        position = position(index, queue.size)
    )
}

/** 播放器对 UI 暴露的实时状态：PiP 资格与宽高比都从这里取。 */
data class PlaybackUiState(
    val isPlaying: Boolean = false,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0
)

/**
 * 播放会话的 UI 侧控制器。
 *
 * 播放器已经搬到 [PlaybackService]（前台服务 + MediaSession），这里只保留：
 * - 队列与游标的 UI 快照（切集时 Compose 要重组）；
 * - 一个懒连接的 [MediaController]，手势/进度条都通过它操作播放器；
 * - 自定义命令：设置队列、立即存进度、停止并清通知。
 *
 * 注意：onCleared 只断开控制器，绝不 release 播放器——Activity 销毁不能把后台播放一起带走。
 */
class PlayerViewModel(app: Application) : AndroidViewModel(app) {

    private val appContext = app.applicationContext

    /** 当前播放队列（离线整剧 / 在线整条线路）与游标；单条播放就是长度为 1 的队列。 */
    private var queue: List<MediaEntry> = emptyList()
    private var index: Int = -1

    private var controller: MediaController? = null
    private var connecting = false
    /** 连接尚未完成时又发起了动作：连上后补发最后一个。 */
    private var pendingAction: ((MediaController) -> Unit)? = null

    private val _cursor = MutableStateFlow(PlayerCursorRules.cursor(index, queue))

    /** 播放会话的唯一可观察状态；起播/切集/自动连播/清空后都会发布新快照。 */
    val cursor: StateFlow<PlayerCursor> = _cursor.asStateFlow()

    private val _controller = MutableStateFlow<MediaController?>(null)

    /** 播放器连接；首次起播时才连，避免一进 App 就绑服务。 */
    val controllerFlow: StateFlow<MediaController?> = _controller.asStateFlow()

    private val _playback = MutableStateFlow(PlaybackUiState())
    val playback: StateFlow<PlaybackUiState> = _playback.asStateFlow()

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            syncIndexFromController()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            publishPlaybackState()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            publishPlaybackState()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            syncIndexFromController()
        }
    }

    /** 当前正在播的条目（null 表示没有播放会话）。 */
    fun currentEntry(): MediaEntry? = _cursor.value.currentEntry

    fun hasNext(): Boolean = _cursor.value.hasNext
    fun hasPrev(): Boolean = _cursor.value.hasPrev

    /** 起播一条媒体（在线流 offlineOnly=false；离线缓存条目 offlineOnly=true 断网可播）。 */
    fun play(entry: MediaEntry) = playQueue(listOf(entry), 0)

    /** 起播一个队列（离线剧全部已下载集 / 在线作品一条线路的全部集）。 */
    fun playQueue(entries: List<MediaEntry>, startIndex: Int) {
        if (entries.isEmpty()) return
        // 先把旧会话的进度存掉；服务端会在 SET_QUEUE 时立即执行。
        saveProgress()
        val start = PlaybackQueueRules.startIndex(startIndex, entries.size)
        queue = entries
        index = start
        publishCursor()
        val payload = PlaybackCommands.encodeQueue(entries, start)
        withController { it.sendSetQueue(payload) }
    }

    fun next() {
        if (!hasNext()) return
        controller?.seekToNextMediaItem()
    }

    fun prev() {
        if (!hasPrev()) return
        controller?.seekToPreviousMediaItem()
    }

    /**
     * 请求服务立即存进度。[synchronous] = true 用 commit 落盘，给退后台/Activity 销毁
     * 这种可能紧接着被系统杀掉的时机；真正的写盘逻辑在 [PlaybackService]。
     */
    fun saveProgress(synchronous: Boolean = false) {
        val controller = controller ?: return
        val args = Bundle().apply { putBoolean(PlaybackCommands.KEY_SYNCHRONOUS, synchronous) }
        runCatching {
            controller.sendCustomCommand(
                SessionCommand(PlaybackCommands.SAVE_PROGRESS, Bundle.EMPTY), args
            )
        }
    }

    /**
     * 返回键 = 停止播放并清掉媒体通知。
     * 命令发出后断开控制器：下次起播会重新连接（服务已在 stopSelf 里退出）。
     */
    fun stopPlayback() {
        queue = emptyList()
        index = -1
        publishCursor()
        _playback.value = PlaybackUiState()
        val controller = controller ?: return
        this.controller = null
        _controller.value = null
        val future = runCatching {
            controller.sendCustomCommand(
                SessionCommand(PlaybackCommands.STOP, Bundle.EMPTY), Bundle.EMPTY
            )
        }.getOrNull()
        val release = Runnable {
            controller.removeListener(playerListener)
            controller.release()
        }
        if (future != null) {
            future.addListener(release, ContextCompat.getMainExecutor(appContext))
        } else {
            release.run()
        }
    }

    private fun publishCursor() {
        _cursor.value = PlayerCursorRules.cursor(index, queue)
    }

    /** Media3 自动连播/手动切集后，把服务端下标同步回 UI 游标。 */
    private fun syncIndexFromController() {
        val controller = controller ?: return
        if (controller.mediaItemCount == 0) return
        val current = controller.currentMediaItemIndex
        if (current in queue.indices && current != index) {
            index = current
            publishCursor()
        }
        publishPlaybackState()
    }

    private fun publishPlaybackState() {
        val controller = controller ?: return
        val next = PlaybackUiState(
            isPlaying = controller.isPlaying,
            videoWidth = controller.videoSize.width,
            videoHeight = controller.videoSize.height
        )
        if (_playback.value != next) _playback.value = next
    }

    /**
     * 懒连接 MediaController。连接期间只保留最后一个动作，避免连点起播时堆一串旧队列。
     */
    private fun withController(action: (MediaController) -> Unit) {
        controller?.let { action(it); return }
        pendingAction = action
        if (connecting) return
        connecting = true
        val token = SessionToken(
            appContext,
            ComponentName(appContext, PlaybackService::class.java)
        )
        val future = MediaController.Builder(appContext, token).buildAsync()
        future.addListener({
            connecting = false
            val connected = runCatching { future.get() }.getOrNull()
            if (connected == null) {
                pendingAction = null
                return@addListener
            }
            connected.addListener(playerListener)
            controller = connected
            _controller.value = connected
            _playback.value = PlaybackUiState(
                isPlaying = connected.isPlaying,
                videoWidth = connected.videoSize.width,
                videoHeight = connected.videoSize.height
            )
            val action = pendingAction
            pendingAction = null
            action?.invoke(connected)
        }, ContextCompat.getMainExecutor(appContext))
    }

    override fun onCleared() {
        // 只断开 UI 控制器：播放器归前台服务所有，Activity 销毁不能把后台播放 release 掉。
        controller?.removeListener(playerListener)
        controller?.release()
        controller = null
        _controller.value = null
        pendingAction = null
    }
}

/** MediaEntry → Media3 MediaItem：请求头与「只读缓存」标记挂在 tag 上，由 [NetworkMediaSourceFactory] 读取。 */
fun MediaEntry.toMediaItem(): MediaItem =
    MediaItem.Builder()
        .setUri(uri)
        .setMediaMetadata(metadata())
        .setTag(NetworkRequestHeaders(networkHeaders, offlineOnly))
        .build()

private fun MediaController.sendSetQueue(payload: Bundle) {
    runCatching {
        sendCustomCommand(
            SessionCommand(PlaybackCommands.SET_QUEUE, Bundle.EMPTY), payload
        )
    }
}
