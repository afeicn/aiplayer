package com.afeicn.aiplayer

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * 全局依赖容器：所有 Store / Engine 在这里按 applicationContext 建一次。
 * 不引 DI 框架，保持 v1 简单。
 */
object AppContainer {
    private val startupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var appContext: Context
        private set

    val sourceStore: OnlineSourceStore by lazy { OnlineSourceStore(appContext) }
    /** 云端下发的内容筛选词表增删（prefs 落盘，冷启动直接复用，不等网络）。 */
    val contentFilterStore: ContentFilterStore by lazy { ContentFilterStore(appContext) }
    val sourceCatalogSync: SourceCatalogSyncManager by lazy {
        SourceCatalogSyncManager(appContext, sourceStore, posterSources, contentFilterStore)
    }
    val searchHistory: SearchHistoryStore by lazy { SearchHistoryStore(appContext) }
    val searchEngine: OnlineSearchEngine by lazy { OnlineSearchEngine(sourceStore) }
    val recommendationStore: RecommendationStore by lazy { RecommendationStore(appContext) }
    val episodeProgress: EpisodeProgressStore by lazy { EpisodeProgressStore(appContext) }
    val downloadPrefs: DownloadPreferences by lazy { DownloadPreferences(appContext) }
    val playbackProgress: PlaybackProgressStore by lazy { PlaybackProgressStore(appContext) }
    val aiSettings: AiSettingsStore by lazy { AiSettingsStore(appContext) }
    /** 源健康状况（域名 → 封锁 / Cloudflare 挑战失败冷却），搜索时据此跳过。 */
    val sourceStatusStore: SourceStatusStore by lazy { SourceStatusStore(appContext) }
    /** 每个源的「返回 / 拦截」累计计数：内容红线的判定依据（见 [SourceContentPolicy]）。 */
    val sourceContentStore: SourceContentStore by lazy { SourceContentStore(appContext) }
    /** 搜索后按源统计拦截量，超红线的源自动停用。 */
    val sourceContentGuard: SourceContentGuard by lazy {
        SourceContentGuard(sourceContentStore, sourceStore)
    }
    /** 海报元数据源（地址列表 + 总开关 + 落库缓存）：搜索结果的海报统一向它要。 */
    val posterSources: PosterSourceStore by lazy { PosterSourceStore(appContext) }
    val posterMetadata: PosterMetadataRepository by lazy {
        PosterMetadataRepository(posterSources, PosterCacheStore(appContext))
    }
    /** 全进程共用的 Cloudflare 预热门禁：失败后 30 分钟内不再启 WebView。 */
    val cloudflareWarmer: CloudflareWarmup by lazy {
        GuardedCloudflareWarmer(CloudflareWarmer(appContext), sourceStatusStore)
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        // 初始化下载核心（SimpleCache + DownloadManager），杀进程后任务自动恢复。
        OfflineDownloadManager.ensureInitialized(appContext)
        // 上一次同步存下来的词表增删先生效，本次搜索就带上；再按日程去拉新清单。
        runCatching { ContentFilter.configure(contentFilterStore.load()) }
        sourceCatalogSync.syncIfDue(startupScope)
    }

    fun syncSourceCatalogIfDue() = sourceCatalogSync.syncIfDue(startupScope)

    /** 已开启且配了 Key 才返回客户端；否则 null（不调模型）。 */
    fun aiClientOrNull(): DeepSeekClient? =
        if (aiSettings.usable()) DeepSeekClient(HttpLlmTransport(aiSettings.baseUrl()), aiSettings.apiKey(), aiSettings.model()) else null

    /** 搜索兜底：包一层 [aiClientOrNull]，不可用返回 null。 */
    fun aiSearchFallbackOrNull(): AiSearchFallback? = aiClientOrNull()?.let { client ->
        AiSearchFallback { keyword, html, base -> client.extractResults(keyword, html, base) }
    }
}

class AIPlayerApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppContainer.init(this)
    }
}

/**
 * 播放进度持久化：按条目 uri 记续播位置；另记最近播放的剧名，供首页「最近播放」大卡。
 */
class PlaybackProgressStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("playback_progress", Context.MODE_PRIVATE)

    /** 集号进度的读写规则独立出来，纯 JVM 单测可直接验证 key/覆盖/越界。 */
    private val episodes = EpisodeIndexStore(object : IntPreferences {
        override fun getInt(key: String, defaultValue: Int): Int = prefs.getInt(key, defaultValue)
        override fun putInt(key: String, value: Int) {
            prefs.edit().putInt(key, value).apply()
        }
        override fun keys(): Set<String> = prefs.all.keys
        override fun remove(key: String) {
            prefs.edit().remove(key).apply()
        }
    })

    init {
        // 老版本按「标题带不带 [全集]」落过两把进度键，互相看不见；启动时并成一把。
        episodes.mergeVariantKeys()
    }

    /**
     * 记一条续播位置。[synchronous] = true 时用 commit 落盘，给「马上可能被系统杀掉」的
     * 时机用（onPause / onCleared）；平时走 apply，不阻塞主线程。
     */
    fun savePosition(uri: String, positionMs: Long, synchronous: Boolean = false) {
        if (positionMs <= 5_000L) return
        val editor = prefs.edit().putLong(PlaybackProgressRules.positionKey(uri), positionMs)
        if (synchronous) editor.commit() else editor.apply()
    }

    fun positionOf(uri: String): Long = prefs.getLong(PlaybackProgressRules.positionKey(uri), 0L)

    fun saveLastSeries(title: String) {
        prefs.edit().putString("last_series", MediaTitle.clean(title)).apply()
    }

    fun lastSeriesTitle(): String? = prefs.getString("last_series", null)

    /**
     * 按剧名记上次播到第几集（首页/选集面板的续播用；0 = 没有记录）。
     * [totalEpisodes] > 0 时顺带记总集数，供之后判断历史值是否越界。
     */
    fun saveLastEpisode(title: String, episodeIndex: Int, totalEpisodes: Int = 0) {
        episodes.save(title, episodeIndex, totalEpisodes)
    }

    fun lastEpisodeOf(title: String): Int = episodes.lastOf(title)

    /** 已知总集数时读取：越界脏值按 0 掩蔽但不回写，总集数只增不减地记住。 */
    fun validatedLastEpisodeOf(title: String, totalEpisodes: Int): Int =
        episodes.sanitized(title, totalEpisodes)

    /**
     * 自愈：早期版本把集号记录覆盖成 1 之后记录本身不可信，但每集断点还在。
     * 记录 ≤1 而断点显示看到更后面时，用断点推出真实集号写回（真机事故：12 集全下，
     * 第 1–5 集都有断点、记录却是 1，首页永远显示「上次看到第 1 集」）。
     * 每次发布首页都跑：被覆盖成 1 的写入还在发生，跑一次修一次才追得上；
     * 条件只在记录 ≤1 时成立，记录已经更新（真的重看第 1 集也算）就不会被改。
     */
    fun repairEpisodeFromPositions(series: List<DownloadedSeries>) {
        if (series.isEmpty()) return
        for (item in series) {
            val entries = item.episodes.map { it.mediaEntry() }
            val recorded = validatedLastEpisodeOf(item.title, item.totalEpisodes)
            val inferred = PlaybackProgressRules.inferredEpisodeFromPositions(
                entries.map { it.episodeNumber },
                entries.map { positionOf(it.uri.toString()) }
            )
            val fixed = PlaybackProgressRules.repairedEpisode(recorded, inferred)
            if (fixed > recorded) saveLastEpisode(item.title, fixed, item.totalEpisodes)
        }
    }

    /** 播过一集就把作品记进「最近浏览」：带续播地址与详情页地址，新记录置顶、同名去重、封顶 12 条。 */
    fun recordPlay(title: String, cover: String, playUrl: String, timeMillis: Long, detailUrl: String = "") {
        val merged = RecentPlayLog.merge(
            RecentPlayLog.decode(prefs.getString("recent", "").orEmpty()),
            RecentPlay(title, cover, timeMillis, playUrl, detailUrl)
        )
        prefs.edit().putString("recent", RecentPlayLog.encode(merged)).apply()
    }

    /** 点进过详情页就记进「最近浏览」：记上详情页地址（供下次直达），只更新时间置顶，不冲掉已有的续播地址。 */
    fun recordView(title: String, cover: String, timeMillis: Long, detailUrl: String = "") {
        recordPlay(title, cover, "", timeMillis, detailUrl)
    }

    fun recentPlays(): List<RecentPlay> =
        RecentPlayLog.decode(prefs.getString("recent", "").orEmpty())

    /**
     * 清空「最近浏览」。只清 recent 这一条记录列表：
     * 集号进度（ep:*）、每集断点（pos:*）、last_series 都不动，删掉浏览记录不会丢续播位置。
     */
    fun clearRecentPlays() {
        prefs.edit().remove("recent").apply()
    }

    /** 最近浏览海报自愈：给同名且封面为空的记录补封面（详情页/搜索结果抓到海报时顺带调用）。 */
    fun patchRecentCover(title: String, cover: String) {
        val current = recentPlays()
        val patched = RecentPlayLog.patchCover(current, title, cover)
        if (patched != current) prefs.edit().putString("recent", RecentPlayLog.encode(patched)).apply()
    }

    /**
     * 下载记录改名后同步续播侧的三处剧名键：集号进度、`last_series`、最近浏览。
     * 漏掉哪一处，那一处就从此读不到续播（按垃圾标题落的键，新名字查不到）。
     * 播放位置 `pos:<uri>` 按 URI 存、下载 URL 不变，不参与改名。
     */
    fun renameSeries(from: String, to: String) {
        val old = MediaTitle.clean(from)
        val fresh = MediaTitle.clean(to)
        if (old.isEmpty() || fresh.isEmpty() || MediaTitle.same(old, fresh)) return
        episodes.moveTitle(old, fresh)
        val last = lastSeriesTitle()
        if (last != null && MediaTitle.same(last, old)) {
            prefs.edit().putString("last_series", fresh).apply()
        }
        val current = recentPlays()
        val renamed = RecentPlayLog.rename(current, old, fresh)
        if (renamed != current) prefs.edit().putString("recent", RecentPlayLog.encode(renamed)).apply()
    }
}
