package com.afeicn.aiplayer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.StatFs
import android.os.SystemClock
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.offline.Downloader
import androidx.media3.exoplayer.offline.DownloaderFactory
import androidx.media3.exoplayer.offline.ProgressiveDownloader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * 离线缓存核心：SimpleCache + DownloadManager + 播放用 CacheDataSource。
 *
 * - 下载：Media3 官方 DownloadManager + [ParallelHlsDownloader]（HLS 并发分片）/ ProgressiveDownloader（MP4）。
 * - 持久化：DownloadManager 用 DefaultDownloadIndex（SQLite），App 被杀后任务可恢复；
 *   片名/请求头等展示字段另存于 [OfflineStore]。
 * - 播放：网络条目统一包一层 CacheDataSource，在线命中缓存不重复下载，离线 BLOCK_ON_CACHE 只读缓存。
 * - 磁盘空间：入队前用 StatFs 预判，不足则不开始；下载中 ENOSPC 也会被 classifyFailure 标成「空间不足」。
 */
@OptIn(UnstableApi::class)
object OfflineDownloadManager {

    private val _downloads = MutableStateFlow<List<OfflineDownload>>(emptyList())
    val downloads: StateFlow<List<OfflineDownload>> = _downloads.asStateFlow()

    /** 单条删除的「撤销窗口」内待真正删除的 id 集合；UI 层据此隐藏条目并显示撤销条。 */
    private val _pendingRemoval = MutableStateFlow<Set<String>>(emptySet())
    val pendingRemoval: StateFlow<Set<String>> = _pendingRemoval.asStateFlow()

    /**
     * 缓存占用文案。目录里有上万个 HLS 分片，统计要遍历整棵文件树，
     * 只能在 IO 线程算、算完缓存，绝不能在主线程或每次轮询时重算。
     */
    private val _cacheSizeText = MutableStateFlow("")
    val cacheSizeTextFlow: StateFlow<String> = _cacheSizeText.asStateFlow()

    /**
     * 缓存占用分解（下载页用）：目录总量里既有下载任务、也有在线播放顺手写入的分片
     * （共用 SimpleCache + NoOpCacheEvictor，播放分片不自动清）。只报总数会误导，
     * 这里拆成「下载 X · 播放缓存 Y」；首页仍用总数，不铺开这串。
     */
    private val _cacheBreakdownText = MutableStateFlow("")
    val cacheBreakdownFlow: StateFlow<String> = _cacheBreakdownText.asStateFlow()
    private var cacheSpaceJob: Job? = null
    private var cacheSpaceComputedAt = 0L
    private var cacheRefreshAfterRemoveJob: Job? = null

    /** 「获取地址中」占位任务的 id 集合（无 Media3 记录，由 [SubscriptionPipeline] 后台解析推进）。 */
    private val _resolvingIds = MutableStateFlow<Set<String>>(emptySet())

    private val removalJobs = mutableMapOf<String, Job>()

    /** 已尝试自愈（回原页重新解析）的下载 id：每个进程每条只试一次，避免反复抓页。 */
    private val healAttemptedIds = mutableSetOf<String>()

    /** 存量巡检正在跑时不再重入：自愈会删记录并触发 refresh，refresh 里不能再扫一遍。 */
    private var healScanning = false

    private var cache: SimpleCache? = null
    private var manager: DownloadManager? = null
    private var index: DefaultDownloadIndex? = null
    private var store: OfflineStore? = null
    private var prefs: DownloadPreferences? = null

    /** 改名台账（原名字 → 新名字 → 剧名 → 季集号 → 来源），用来回溯与按批撤销。 */
    private var renameStore: EpisodeRenameStore? = null
    private val failureByDownloadId = mutableMapOf<String, Throwable>()

    /** 超级岛同步需要 Context；只存 applicationContext，避免泄漏 Activity。 */
    private var appContext: Context? = null
    private val speedTracker = DownloadSpeedTracker()

    /** 会出现在岛上的活动状态（不包含「获取地址中」占位任务，那里没有真实进度）。 */
    private val islandActiveStates = setOf(
        DownloadTaskState.QUEUED,
        DownloadTaskState.DOWNLOADING,
        DownloadTaskState.PAUSED,
        DownloadTaskState.WAITING_NETWORK,
        DownloadTaskState.WAITING_WIFI
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var monitorJob: Job? = null
    private var migrationJob: Job? = null

    /** 单条删除的撤销窗口时长。 */
    const val UNDO_WINDOW_MS = 5_000L

    /** 删除后补算缓存占用的延时：Media3 删文件是异步的，等它落地再统计。 */
    const val CACHE_REFRESH_AFTER_REMOVE_MS = 1_000L

    /** 播放缓存上限：在线播放分片写独立目录，超过这个量 LRU 淘汰最久没碰的。 */
    const val PLAYBACK_CACHE_LIMIT_BYTES = 2L shl 30

    private var playbackCache: SimpleCache? = null
    private var cacheDatabase: StandaloneDatabaseProvider? = null

    @Synchronized
    fun ensureInitialized(context: Context): DownloadManager {
        manager?.let { return it }
        val ctx = context.applicationContext
        appContext = ctx
        val database = StandaloneDatabaseProvider(ctx)
        cacheDatabase = database
        val cacheDir = File(ctx.filesDir, "downloads")
        val simpleCache = SimpleCache(cacheDir, NoOpCacheEvictor(), database)
        cache = simpleCache
        val localStore = OfflineStore(ctx)
        store = localStore
        renameStore = EpisodeRenameStore(ctx)
        val localIndex = DefaultDownloadIndex(database)
        index = localIndex
        val downloaderFactory = OfflineDownloaderFactory(ctx, simpleCache, localStore)
        val dm = DownloadManager(ctx, localIndex, downloaderFactory)
        dm.addListener(object : DownloadManager.Listener {
            override fun onInitialized(downloadManager: DownloadManager) {
                // DownloadManager 是异步初始化的：构造完立刻 applyNetworkGate 时还读不到既有任务，
                // 上次遗留的「等待网络/等待 WiFi」任务会一直停着。初始化完成后再重估一次。
                applyNetworkGate()
                refresh()
                // 存量巡检：旧版本把坏地址落进库的下载，启动时就回原页重新解析，用户不用手动删。
                scope.launch { healBrokenItems() }
            }
            override fun onDownloadChanged(downloadManager: DownloadManager, download: Download, finalException: Exception?) {
                if (finalException != null) {
                    failureByDownloadId[download.request.id] = finalException
                    maybeHealExpiredLink(download, finalException)
                } else {
                    failureByDownloadId.remove(download.request.id)
                }
                // 下载完的这一条先攒着，等一批都完成再统一整理名字（见 queueNamingTidy）。
                if (download.state == Download.STATE_COMPLETED) queueNamingTidy(listOf(download.request.id))
                refresh()
            }
            override fun onDownloadRemoved(downloadManager: DownloadManager, download: Download) {
                failureByDownloadId.remove(download.request.id)
                refresh()
            }
            override fun onDownloadsPausedChanged(downloadManager: DownloadManager, downloadsPaused: Boolean) = refresh()
            override fun onIdle(downloadManager: DownloadManager) = refresh()
        })
        dm.resumeDownloads()
        manager = dm
        prefs = DownloadPreferences(ctx)
        NetworkStatusMonitor.start(ctx)
        // WiFi ↔ 移动数据切换时自动暂停/恢复排队任务（不打断用户手动暂停）。
        monitorJob?.cancel()
        monitorJob = scope.launch {
            NetworkStatusMonitor.current.collect {
                applyNetworkGate()
                refresh()
            }
        }
        applyNetworkGate()
        refresh()
        // 存量数据规整：后台线程跑（不阻塞首屏），跑完有变更再刷新一次列表。
        // 只跑一次（prefs 里的 schema_version 闸门），已是最新版本时直接跳过。
        migrationJob?.cancel()
        migrationJob = scope.launch {
            val changed = withContext(Dispatchers.IO) {
                runCatching { localStore.migrateIfNeeded() }.getOrDefault(false)
            }
            if (changed) refresh()
            queueNamingCatchUp()
        }
        return dm
    }

    fun cache(context: Context): Cache? {
        ensureInitialized(context)
        return cache
    }

    /**
     * 播放专用缓存：在线播放的分片写 `files/playback_cache` 独立目录，
     * 超过 [PLAYBACK_CACHE_LIMIT_BYTES] 由 LRU 淘汰最久没碰的。
     * 和下载目录分开是因为下载缓存绝不能被自动淘汰（那边用 NoOpCacheEvictor），
     * 而播放分片不设上限就会无限涨（旧版共用目录实测涨到 60 GB）。
     */
    @Synchronized
    fun playbackCache(context: Context): Cache? {
        playbackCache?.let { return it }
        val ctx = context.applicationContext
        appContext = ctx
        val dir = File(ctx.filesDir, "playback_cache")
        val database = cacheDatabase ?: StandaloneDatabaseProvider(ctx).also { cacheDatabase = it }
        return runCatching {
            SimpleCache(dir, LeastRecentlyUsedCacheEvictor(PLAYBACK_CACHE_LIMIT_BYTES), database)
        }.getOrNull()?.also { playbackCache = it }
    }

    /**
     * 清理播放缓存：逐键 removeResource（正被播放占用的 span 释放后才删文件，播放中调用安全）。
     * 会碰缓存库，调用方放后台线程。
     */
    fun clearPlaybackCache(context: Context) {
        val target = playbackCache(context) ?: return
        runCatching { target.getKeys().forEach { target.removeResource(it) } }
    }

    /** 播放缓存当前占用（字节）；缓存不可用时 -1。getCacheSpace 是内存计数，不扫盘。 */
    fun playbackCacheBytes(context: Context): Long =
        runCatching { playbackCache(context)?.getCacheSpace() ?: -1L }.getOrDefault(-1L)

    fun manager(context: Context): DownloadManager = ensureInitialized(context)

    /** 入队一个下载任务。重复任务复用、磁盘不足不开始、非法地址拒绝，结果以 [EnqueueResult] 表达。 */
    fun enqueue(context: Context, item: OfflineItem): EnqueueResult {
        if (!OfflineDownloadRules.isUsableStreamUrl(item.url)) return EnqueueResult.INVALID_URL
        ensureInitialized(context)
        val id = OfflineDownloadRules.downloadIdFor(item.url)
        if (downloadIds().contains(id)) return EnqueueResult.DUPLICATE
        if (!OfflineDownloadRules.hasEnoughSpace(availableBytes(context), 0L)) return EnqueueResult.NO_SPACE
        store?.save(item.copy(id = id))
        val allowed = DownloadNetworkGate.isAllowed(NetworkStatusMonitor.currentKind(), prefs?.allowMobileData() ?: false)
        val stopReason = if (allowed) Download.STOP_REASON_NONE else OfflineDownloadRules.STOP_REASON_WAITING_NETWORK
        DownloadService.sendAddDownload(context, OfflineDownloadService::class.java, buildRequest(item.copy(id = id)), stopReason, true)
        refresh()
        return if (allowed) EnqueueResult.STARTED else EnqueueResult.WAITING_NETWORK
    }

    /**
     * 「立即反馈」阶段：为选中的每集落一条「获取地址中」占位记录（无 Media3 记录），并立即刷新。
     * 真实地址由 [SubscriptionPipeline] 后台协程解析，成功后调用 [promoteResolved]、失败调 [failResolving]。
     */
    fun registerResolving(context: Context, items: List<OfflineItem>) {
        if (items.isEmpty()) return
        ensureInitialized(context)
        items.forEach { store?.save(it) }
        _resolvingIds.value = _resolvingIds.value + items.map { it.id }.toSet()
        refresh()
    }

    /** 解析成功：移除占位记录，转成真实下载任务入队（内部去重 + 落库 + 建 Media3 请求）。 */
    fun promoteResolved(context: Context, placeholderId: String, realItem: OfflineItem) {
        ensureInitialized(context)
        _resolvingIds.value = _resolvingIds.value - placeholderId
        store?.remove(placeholderId)
        enqueue(context, realItem)
        // 无论入队结果如何（含重复/非法/无空间）都立即刷新，确保占位记录不再展示为「获取地址中」。
        refresh()
    }

    // ==================== 下载收尾：整理名字 ====================

    /**
     * 一趟整理的结果，界面据此给一条反馈（并挂「撤销」）。
     * @param sample 一个改后的文件名，反馈里举这一个例子就够看懂
     * @param skipped 规则与模型都认不出名字、因此原样没动的条数
     */
    data class NamingTidyResult(val batchId: String, val renamed: Int, val sample: String, val usedAi: Boolean, val skipped: Int)

    private val _namingTidy = MutableSharedFlow<NamingTidyResult>(extraBufferCapacity = 8)
    val namingTidyFlow: SharedFlow<NamingTidyResult> = _namingTidy.asSharedFlow()

    /**
     * 完成事件攒批的空窗：一次下载整部剧会连着完成几十条，攒够这段时间没有新完成事件才跑一趟。
     * 这也是「同一批只调一次模型」的实现方式 —— 一趟整理最多一次网络请求。
     */
    const val NAMING_TIDY_DEBOUNCE_MS = 4_000L

    /** 一趟整理最多问模型多少条标题（一次请求送完，再多也没必要）。 */
    private const val NAMING_TIDY_AI_LIMIT = 40

    /** 存量补整理一次最多看多少条记录（刚升级到本功能时库里可能已有几百条脏名字）。 */
    private const val NAMING_TIDY_CATCHUP_LIMIT = 300

    private val pendingTidyIds = mutableSetOf<String>()
    private var namingTidyJob: Job? = null

    /**
     * 把刚完成的条目攒进当前这一批；空窗 [NAMING_TIDY_DEBOUNCE_MS] 内没有新的完成事件就整理这一批。
     *
     * 只登记本次任务完成的 id：不扫全库、不碰磁盘目录，用户手动改过的名字（`tidiedAt > 0`）也进不来。
     */
    private fun queueNamingTidy(ids: Collection<String>) {
        if (ids.isEmpty() || store == null || renameStore == null) return
        if (prefs?.tidyNaming() != true) return
        pendingTidyIds += ids
        namingTidyJob?.cancel()
        namingTidyJob = scope.launch {
            delay(NAMING_TIDY_DEBOUNCE_MS)
            val batch = pendingTidyIds.toSet()
            pendingTidyIds.clear()
            runNamingTidy(batch)
        }
    }

    /**
     * 第一次带这个功能时，库里的下载用的还是源站那串脏名字，补一趟整理，
     * 否则用户升级后看到的还是原来那副样子。同一份数据只补这一次（prefs 里的闸门），
     * 之后只有新的完成事件会触发。范围仍然只有自己的下载记录，不扫磁盘。
     */
    private suspend fun queueNamingCatchUp() {
        val localStore = store ?: return
        val preferences = prefs ?: return
        if (!preferences.tidyNaming() || preferences.namingCatchUpDone()) return
        preferences.setNamingCatchUpDone(true)
        val ids = withContext(Dispatchers.IO) {
            localStore.items()
                .filter { it.tidiedAt == 0L && it.resolveDetailUrl.isBlank() }
                .take(NAMING_TIDY_CATCHUP_LIMIT)
                .map { it.id }
        }
        queueNamingTidy(ids)
    }

    /**
     * 整理一批下载记录的名字：规则先挖（季、集号、年份都优先用落库的结构化字段），
     * 规则认不出的那几条才问一次模型；一次读一次写，写成功才记台账、才搬续播进度键。
     *
     * 不动的东西：`id`（SHA-256(url)）、`url`、请求头 —— 缓存命中、按 id 删除、`pos:<uri>` 播放位置
     * 全靠这三样，所以改名对播放与续播没有影响（按剧名做键的集号进度由 renameSeries 跟着搬）。
     */
    private suspend fun runNamingTidy(ids: Set<String>) {
        // 整理只是收尾的加分项：里面任何一步出问题（坏 JSON、模型返回意外形状）都不能连累下载本身，
        // 更不能让整个进程挂掉。失败就当作这一批没整理，下次完成事件再试。
        runCatching { runNamingTidyInner(ids) }
    }

    private suspend fun runNamingTidyInner(ids: Set<String>) {
        val localStore = store ?: return
        val ledger = renameStore ?: return
        if (prefs?.tidyNaming() != true) return
        val all = withContext(Dispatchers.IO) { localStore.items() }
        val byId = all.associateBy { it.id }
        val candidates = all.filter { it.id in ids && it.tidiedAt == 0L && it.resolveDetailUrl.isBlank() }
        if (candidates.isEmpty()) return

        val needsModel = candidates.filter { EpisodeTitleRules.needsModel(it) }
        var usedAi = false
        val hints = if (needsModel.isEmpty()) emptyMap() else AppContainer.aiClientOrNull()?.let { client ->
            usedAi = true
            withContext(Dispatchers.IO) {
                client.extractTidyHints(needsModel.map { it.title }.distinct().take(NAMING_TIDY_AI_LIMIT))
            }.associateBy { it.raw.trim() }
        }.orEmpty()

        // 撞名要比对整库已有的文件名，不然改完两部剧会撞成同一个名字同一个集号。
        val takenNames = all.filterNot { it.id in ids }.map { EpisodeTitleRules.currentFileName(it) }.toSet()
        val batch = EpisodeTitleRules.planBatch(candidates, hints, takenNames)
        val now = System.currentTimeMillis()
        val updates = mutableMapOf<String, OfflineItem>()
        batch.plans.forEach { plan ->
            byId[plan.id]?.let { current ->
                updates[plan.id] = current.copy(
                    title = plan.newTitle,
                    episodeName = plan.newEpisodeName,
                    season = plan.season,
                    episodeNumber = plan.episode,
                    aliases = plan.aliases,
                    tidiedAt = now
                )
            }
        }
        // 本来就已经是这个名字的：只补时间戳，下一批不再重复审它。
        (batch.settledIds - updates.keys).forEach { id ->
            byId[id]?.let { updates[id] = it.copy(tidiedAt = now) }
        }
        if (updates.isEmpty()) return

        val applied = localStore.renameItems(updates)
        if (applied.isEmpty()) return
        val tidyBatchId = "tidy-" + now.toString(36)
        val appliedPlans = batch.plans.filter { it.id in applied }
        ledger.append(appliedPlans.map { plan ->
            EpisodeRename(
                id = plan.id,
                batchId = tidyBatchId,
                oldTitle = plan.oldTitle,
                newTitle = plan.newTitle,
                oldEpisodeName = plan.oldEpisodeName,
                newEpisodeName = plan.newEpisodeName,
                oldFileName = plan.oldFileName,
                newFileName = plan.newFileName,
                folder = plan.folder,
                season = plan.season,
                episode = plan.episode,
                sourceName = plan.sourceName,
                at = now,
                fromAi = plan.fromAi
            )
        })
        // 集号进度按剧名做键（`ep:` / `eptotal:`），改名后要搬到新键；最近浏览与 last_series 同理。
        appliedPlans.forEach { AppContainer.playbackProgress.renameSeries(it.oldTitle, it.newTitle) }
        _namingTidy.emit(
            NamingTidyResult(
                batchId = tidyBatchId,
                renamed = appliedPlans.size,
                sample = appliedPlans.firstOrNull()?.newFileName.orEmpty(),
                usedAi = usedAi,
                skipped = batch.unresolvedIds.size
            )
        )
        refresh()
    }

    /**
     * 撤销一批改名：名字与集名还原，集号进度键搬回原名，台账摘掉这一批。
     *
     * `tidiedAt` 故意保留 —— 撤销就是明确表示不要用自动起的名字，之后的巡检不能再把它改回去。
     * @return 真正还原的条数（0 表示这一批已经不存在，比如条目已被删除）
     */
    fun undoNamingTidy(batchId: String): Int {
        val localStore = store ?: return 0
        val ledger = renameStore ?: return 0
        val entries = ledger.entriesOf(batchId)
        if (entries.isEmpty()) return 0
        val byId = localStore.items().associateBy { it.id }
        val updates = entries.mapNotNull { entry ->
            byId[entry.id]?.let { entry.id to it.copy(title = entry.oldTitle, episodeName = entry.oldEpisodeName) }
        }.toMap()
        localStore.renameItems(updates)
        entries.forEach { entry ->
            if (entry.id in updates) AppContainer.playbackProgress.renameSeries(entry.newTitle, entry.oldTitle)
        }
        ledger.removeBatch(batchId)
        refresh()
        return updates.size
    }

    /** 改名台账（回溯用，界面不铺开；调试与排查时按批次查对照）。 */
    fun renameLog(): List<EpisodeRename> = renameStore?.all().orEmpty()

    /** 解析失败：占位记录仍在库里，离开 [ _resolvingIds ] 后即以 FAILED（获取地址失败）展示。 */
    fun failResolving(placeholderId: String) {
        _resolvingIds.value = _resolvingIds.value - placeholderId
        refresh()
    }

    fun pause(context: Context, id: String) {
        ensureInitialized(context)
        DownloadService.sendSetStopReason(context, OfflineDownloadService::class.java, id, OfflineDownloadRules.STOP_REASON_PAUSED, true)
    }

    fun resume(context: Context, id: String) {
        ensureInitialized(context)
        val allowed = DownloadNetworkGate.isAllowed(NetworkStatusMonitor.currentKind(), prefs?.allowMobileData() ?: false)
        val stopReason = if (allowed) Download.STOP_REASON_NONE else OfflineDownloadRules.STOP_REASON_WAITING_NETWORK
        DownloadService.sendSetStopReason(context, OfflineDownloadService::class.java, id, stopReason, true)
    }

    /** 设置页开关变化后立即重估闸门：恢复或暂停队列中的任务。 */
    fun onNetworkPreferenceChanged() {
        applyNetworkGate()
        refresh()
    }

    /** 失败任务重试：终态任务不在 currentDownloads，需直接移除后以相同 id 重新入队。 */
    fun retry(context: Context, id: String) {
        ensureInitialized(context)
        val item = store?.item(id) ?: return
        // 坏地址重入队只会再失败一次：先回原页重新解析，解析不了才退回原逻辑。
        if (!OfflineDownloadRules.isUsableStreamUrl(item.url)) {
            healAttemptedIds.remove(id)
            if (healItem(context, item)) return
        }
        val dm = manager ?: return
        dm.removeDownload(id)
        val allowed = DownloadNetworkGate.isAllowed(NetworkStatusMonitor.currentKind(), prefs?.allowMobileData() ?: false)
        val stopReason = if (allowed) Download.STOP_REASON_NONE else OfflineDownloadRules.STOP_REASON_WAITING_NETWORK
        dm.addDownload(buildRequest(item), stopReason)
        failureByDownloadId.remove(id)
        refresh()
    }

    /**
     * 存量巡检：库里有地址形态已经坏掉（网页 JS 转义没还原、站点域名和 CDN 拼在一起）的记录，
     * 带上详情页和集号的就地回原页重新解析。升级后打开应用就会自愈，不用手动删任务重下。
     */
    private fun healBrokenItems() {
        if (healScanning) return
        val localStore = store ?: return
        val ctx = appContext ?: return
        val broken = localStore.items().filter {
            it.resolveDetailUrl.isBlank() && !OfflineDownloadRules.isUsableStreamUrl(it.url)
        }
        if (broken.isEmpty()) return
        healScanning = true
        try {
            broken.forEach { healItem(ctx, it) }
        } finally {
            healScanning = false
        }
    }

    /** 链接失效（403/404/410）也由本机回原页重取一次真实地址；网络、空间类失败不触发，避免无意义重试。 */
    private fun maybeHealExpiredLink(download: Download, error: Throwable) {
        if (download.state != Download.STATE_FAILED) return
        if (OfflineDownloadRules.classifyFailure(error) != OfflineFailureReason.LINK_EXPIRED) return
        val ctx = appContext ?: return
        val item = store?.item(download.request.id) ?: return
        healItem(ctx, item)
    }

    /**
     * 用详情页 + 集号重新解析一条下载的真实地址：删掉旧任务，以「获取地址中」占位接手，
     * 解析成功后自动重新入队；每条任务每个进程只试一次。
     */
    private fun healItem(context: Context, item: OfflineItem): Boolean {
        if (item.detailUrl.isBlank()) return false
        val index = OfflineDownloadRules.episodeIndexOf(item)
        if (index <= 0) return false
        if (!healAttemptedIds.add(item.id)) return false
        val placeholder = SubscriptionPipeline.resolvingPlaceholder(
            dramaTitle = item.title,
            source = SubscriptionPipeline.sourceFor(item),
            detailUrl = item.detailUrl.trim(),
            index = index,
            cover = item.cover
        )
        remove(context, item.id)
        SubscriptionPipeline.reResolve(context, placeholder)
        return true
    }

    fun remove(context: Context, id: String) {
        ensureInitialized(context)
        DownloadService.sendRemoveDownload(context, OfflineDownloadService::class.java, id, true)
        store?.remove(id)
        failureByDownloadId.remove(id)
        _resolvingIds.value = _resolvingIds.value - id
        refresh()
        refreshCacheSpaceAfterRemoval(context)
    }

    /**
     * 单条删除（可撤销）：先进入 5 秒撤销窗口，期间条目从列表隐藏并显示「撤销」；
     * 超时或用户没点撤销才真正删除。撤销窗口内重复删除同一 id 会重置计时。
     */
    fun removeWithUndo(context: Context, id: String) {
        ensureInitialized(context)
        removalJobs[id]?.cancel()
        _pendingRemoval.value = _pendingRemoval.value + id
        removalJobs[id] = scope.launch {
            kotlinx.coroutines.delay(UNDO_WINDOW_MS)
            doRemove(context, id)
            removalJobs.remove(id)
            _pendingRemoval.value = _pendingRemoval.value - id
        }
    }

    /** 撤销窗口内点「撤销」：取消待删除，条目重新出现在列表里。 */
    fun undoRemove(id: String) {
        removalJobs.remove(id)?.cancel()
        _pendingRemoval.value = _pendingRemoval.value - id
        refresh()
    }

    private fun doRemove(context: Context, id: String) {
        DownloadService.sendRemoveDownload(context, OfflineDownloadService::class.java, id, true)
        store?.remove(id)
        failureByDownloadId.remove(id)
        refresh()
        refreshCacheSpaceAfterRemoval(context)
    }

    /** 设置页「清理全部」：移除所有任务、清元数据、删缓存目录并停前台服务。 */    fun clearAll(context: Context) {
        val ctx = context.applicationContext
        val localManager = manager
        val localIndex = index
        val localCache = cache
        if (localManager != null && localIndex != null) {
            val ids = downloadIds()
            localManager.release()
            ids.forEach { runCatching { localIndex.removeDownload(it) } }
            store?.clear()
            localCache?.release()
        } else {
            OfflineStore(ctx).clear()
        }
        failureByDownloadId.clear()
        manager = null
        cache = null
        index = null
        store = null
        _resolvingIds.value = emptySet()
        val dir = File(ctx.filesDir, "downloads")
        runCatching { SimpleCache.delete(dir, StandaloneDatabaseProvider(ctx)) }
        if (dir.exists()) runCatching { dir.deleteRecursively() }
        runCatching { ctx.stopService(Intent(ctx, OfflineDownloadService::class.java)) }
        _downloads.value = emptyList()
        refreshCacheSpace(ctx, force = true)
    }

    /**
     * 兜底定位成功后把详情页回写到这部剧的所有条目（老数据下次就不用再搜了）。
     * 剧名比对用清洗后的归一化名字，历史脏标题也能命中。
     */
    fun backfillDetailUrl(context: Context, title: String, detailUrl: String, sourceName: String = "") {
        val url = detailUrl.trim()
        if (url.isEmpty()) return
        ensureInitialized(context)
        val localStore = store ?: return
        localStore.updateAll { item -> ContinueDownloadRules.patchDetailUrl(item, title, url, sourceName) }
        refresh()
    }

    /** 海报回填：详情页/搜索结果拿到海报 URL 后，补进这部剧所有海报为空的下载记录。 */
    fun backfillCover(context: Context, title: String, cover: String) {
        if (cover.isBlank()) return
        ensureInitialized(context)
        val localStore = store ?: return
        localStore.updateAll { item -> OfflineDownloadRules.patchCover(item, title, cover) }
        refresh()
    }

    /**
     * 简介自愈：简介为空但存了详情页地址的老下载记录，抓详情页提取简介回填
     * （每次最多 [maxTitles] 部，节奏同海报自愈；启动调度由 UI 层接线调用）。
     * 同一部剧的多集按归一化剧名归组，只抓一次详情页、整部一起补。
     */
    suspend fun backfillMissingBlurbs(context: Context, maxTitles: Int = 5, fetcher: PageFetcher = defaultPageFetcher(context)) {
        ensureInitialized(context)
        val localStore = store ?: return
        val marks = context.getSharedPreferences("blurb_backfill", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val targets = withContext(kotlinx.coroutines.Dispatchers.IO) {
            localStore.items()
                .filter { it.blurb.isBlank() && it.detailUrl.isNotBlank() }
                .groupBy { MediaTitle.normalize(MediaTitle.core(it.title)) }
                .filterKeys { it.isNotEmpty() }
                // 试过但抓不到（改版/防盗链）的冷却 7 天：否则同一批坏链接每次启动占满额度，
                // 排在后面的剧永远轮不到。
                .filterKeys { marks.getLong(it, 0L) + 7L * 24 * 3600_000 < now }
                .values.take(maxTitles)
        }
        var patched = false
        for (group in targets) {
            marks.edit().putLong(MediaTitle.normalize(MediaTitle.core(group.first().title)), now).apply()
            val detailUrl = group.firstNotNullOfOrNull { it.detailUrl.trim().takeIf(String::isNotEmpty) } ?: continue
            val referer = group.firstNotNullOfOrNull { it.headers["Referer"]?.takeIf { value -> value.isNotBlank() } }
            val blurb = try {
                withContext(kotlinx.coroutines.Dispatchers.IO) { VodBlurbParser.extract(fetcher.fetch(detailUrl, referer).body) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e // 作用域取消必须放行，不能当「没抓到」继续下一部。
            } catch (e: Exception) {
                ""
            }
            if (blurb.isBlank()) continue
            val title = group.first().title
            withContext(kotlinx.coroutines.Dispatchers.IO) {
                localStore.updateAll { item -> OfflineDownloadRules.patchBlurb(item, title, blurb) }
            }
            patched = true
        }
        // 整轮只刷一次索引，别每补一部读一遍 DownloadManager。
        if (patched) withContext(kotlinx.coroutines.Dispatchers.IO) { refresh() }
    }

    /** 统计下载目录占用（含在线播放顺手写入的缓存分片）。会遍历文件树，调用方必须在后台线程。 */
    fun cacheSpaceBytes(context: Context): Long {
        val dir = File(context.applicationContext.filesDir, "downloads")
        if (!dir.exists()) return 0L
        return runCatching {
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
    }

    /**
     * 缓存占用文案（同步返回当前缓存值，不会碰文件树）。
     *
     * 第一次调用返回空串，同时把统计排到 IO 线程；算完后 [cacheSizeTextFlow] 更新，
     * UI 下一次轮询/重组就能拿到。轮询频率再高也只按 [CacheSpaceRules.TTL_MS] 重算。
     */
    fun cacheSizeText(context: Context): String {
        refreshCacheSpace(context)
        return _cacheSizeText.value
    }

    /** 后台重算缓存占用；[force] = false 时按 TTL 去重，重复调用不重复遍历。 */
    fun refreshCacheSpace(context: Context, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!CacheSpaceRules.shouldRefresh(now, cacheSpaceComputedAt, cacheSpaceJob?.isActive == true, force)) {
            return
        }
        cacheSpaceComputedAt = now
        cacheSpaceJob = scope.launch {
            // 下载占用按任务快照算（Media3 报的字节数），播放缓存 = 目录总量 - 下载占用。
            val snapshot = downloads.value
            val (total, downloadBytes) = withContext(Dispatchers.IO) {
                cacheSpaceBytes(context) to snapshot.sumOf { OfflineSelectionRules.sizeBytes(it) }
            }
            _cacheSizeText.value = OfflineDownloadRules.formatBytes(total)
            _cacheBreakdownText.value = "下载 ${OfflineDownloadRules.formatBytes(downloadBytes)} · 播放缓存 " +
                OfflineDownloadRules.formatBytes((total - downloadBytes).coerceAtLeast(0L))
        }
    }

    /**
     * 删除任务后强制重算缓存占用（绕开 TTL）。批量删除会连调多次，只保留最后一条计时链；
     * 延时两轮：第一轮抓大多数场景，第二轮兜 Media3 异步删文件晚落地的尾巴。
     */
    private fun refreshCacheSpaceAfterRemoval(context: Context) {
        // 每来一次删除就重置窗口：批量删时以最后一次删除为起点往后算。
        cacheRefreshAfterRemoveJob?.cancel()
        cacheRefreshAfterRemoveJob = scope.launch {
            kotlinx.coroutines.delay(CACHE_REFRESH_AFTER_REMOVE_MS)
            refreshCacheSpace(context, force = true)
            kotlinx.coroutines.delay(CACHE_REFRESH_AFTER_REMOVE_MS)
            refreshCacheSpace(context, force = true)
        }
    }

    fun downloadIds(): Set<String> {
        val active = manager?.currentDownloads?.map { it.request.id }.orEmpty()
        val terminal = runCatching {
            index?.getDownloads(Download.STATE_COMPLETED, Download.STATE_FAILED)?.use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getDownload().request.id) }
            }.orEmpty()
        }.getOrDefault(emptyList())
        return (active + terminal).toSet()
    }

    private fun availableBytes(context: Context): Long =
        StatFs(context.applicationContext.filesDir.absolutePath).availableBytes

    private fun buildRequest(item: OfflineItem): DownloadRequest {
        val mimeType = when {
            item.isHls -> MimeTypes.APPLICATION_M3U8
            item.extension == "mp4" || item.url.substringBefore('?').endsWith(".mp4") -> MimeTypes.VIDEO_MP4
            else -> null
        }
        val builder = DownloadRequest.Builder(item.id, Uri.parse(item.url))
        mimeType?.let { builder.setMimeType(it) }
        return builder.build()
    }

    /** 立即重读 DownloadManager 当前任务并刷新 UI 状态（进度每 800ms 轮询一次）。 */
    fun refresh() {
        doRefresh()
    }

    /** 网络闸门：WiFi/开启开关时恢复等待中的任务；移动数据且关闭开关时暂停排队与下载中的任务。 */
    private fun applyNetworkGate() {
        val dm = manager ?: return
        val allowed = DownloadNetworkGate.isAllowed(NetworkStatusMonitor.currentKind(), prefs?.allowMobileData() ?: false)
        dm.currentDownloads.forEach { download ->
            OfflineDownloadRules.networkGateStopReason(download.state, download.stopReason, allowed)
                ?.let { stopReason -> dm.setStopReason(download.request.id, stopReason) }
        }
    }

    /**
     * 集级并发闸门：同时下载不超过当前节奏档的 episodeCap，多出来的挂起排队。
     * FIFO 按本地库插入顺序；用户暂停、网络停因的任务不受影响。
     */
    private fun applyThrottleGate() {
        val dm = manager ?: return
        val pace = DownloadPace.fromId(prefs?.downloadPace())
        val rank = store?.items()?.mapIndexed { i, item -> item.id to i }?.toMap().orEmpty()
        val entries = dm.currentDownloads
            .filter { it.state != Download.STATE_REMOVING }
            .map { OfflineDownloadRules.ThrottleEntry(it.request.id, it.state, it.stopReason) }
            .sortedBy { rank[it.id] ?: Int.MAX_VALUE }
        val (toThrottle, toRelease) = OfflineDownloadRules.throttlePlan(entries, pace.episodeCap)
        android.util.Log.d(
            "ThrottleGate",
            "cap=${pace.episodeCap} entries=${entries.map { "${it.state}/${it.stopReason}" }} " +
                "throttle=${toThrottle.size} release=${toRelease.size}"
        )
        if (toThrottle.isEmpty() && toRelease.isEmpty()) return
        val allowed = DownloadNetworkGate.isAllowed(NetworkStatusMonitor.currentKind(), prefs?.allowMobileData() ?: false)
        val releaseReason = if (allowed) Download.STOP_REASON_NONE else OfflineDownloadRules.STOP_REASON_WAITING_NETWORK
        toThrottle.forEach { dm.setStopReason(it, OfflineDownloadRules.STOP_REASON_THROTTLED) }
        toRelease.forEach { dm.setStopReason(it, releaseReason) }
    }

    /** 节奏档变更后立即重估：分片节奏套新档，集级闸门重新排队/放行。 */
    fun onPaceChanged() {
        SegmentThrottle.applyPolicy(DownloadPace.fromId(prefs?.downloadPace()))
        applyThrottleGate()
        refresh()
    }

    /**
     * 回到前台时补一次网络重估：厂家省电策略下默认网络回调可能延迟或漏发，
     * 用户从后台切回来时按当前网络立即恢复/暂停等待中的任务。
     */
    fun onAppForeground(context: Context) {
        ensureInitialized(context)
        // 已启动时只重读 activeNetwork，不重复注册回调。
        NetworkStatusMonitor.start(context)
        applyNetworkGate()
        refresh()
    }

    private fun doRefresh() {
        val dm = manager ?: return
        val localStore = store ?: return
        // 先过集级闸门再算展示：有任务完成/移除时，排队中的下一条会被放行。
        applyThrottleGate()
        val items = localStore.items().associateBy { it.id }
        // 活动任务（排队/下载/暂停/重启）在 currentDownloads 里；完成/失败是终态，需单独从索引读。
        val active = dm.currentDownloads.filter { it.state != Download.STATE_REMOVING }
        val terminal = runCatching {
            index?.getDownloads(Download.STATE_COMPLETED, Download.STATE_FAILED)?.use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getDownload()) }
            }.orEmpty()
        }.getOrDefault(emptyList())
        val merged = (active + terminal).distinctBy { it.request.id }
        // 测速采样：Media3 只给累计字节，速度要在相邻两次刷新之间差分。
        val sampledAt = System.currentTimeMillis()
        val activeIds = mutableSetOf<String>()
        merged.forEach { download ->
            if (OfflineDownloadRules.mapState(download.state, download.stopReason) in islandActiveStates) {
                speedTracker.sample(download.request.id, download.bytesDownloaded, sampledAt)
                activeIds += download.request.id
            }
        }
        speedTracker.retain(activeIds)
        val result = merged.map { download ->
            val item = items[download.request.id] ?: OfflineItem(
                id = download.request.id,
                title = download.request.uri.toString().substringAfterLast('/').ifBlank { "未命名下载" },
                url = download.request.uri.toString()
            )
            OfflineDownload(
                item = item,
                state = OfflineDownloadRules.mapState(download.state, download.stopReason),
                downloadedBytes = download.bytesDownloaded,
                totalBytes = download.contentLength,
                percent = download.percentDownloaded,
                failure = failureByDownloadId[download.request.id]
                    ?.let { OfflineDownloadRules.classifyFailure(it) }
                    ?: if (download.state == Download.STATE_FAILED) OfflineFailureReason.UNKNOWN
                    else OfflineFailureReason.NONE,
                completedAt = download.updateTimeMs,
                speedBytesPerSec = speedTracker.speedOf(download.request.id)
            )
        }
        // 「获取地址中 / 获取地址失败」的占位任务没有 Media3 记录，靠 [OfflineStore] 里的
        // resolveDetailUrl 标记识别：[ _resolvingIds ] 内为获取地址中，否则为获取地址失败。
        val resolvingIds = _resolvingIds.value
        val resolveItems = localStore.items().filter { it.resolveDetailUrl.isNotBlank() }
        val resolveDownloads = resolveItems.map { item ->
            val resolving = item.id in resolvingIds
            OfflineDownload(
                item = item,
                state = if (resolving) DownloadTaskState.RESOLVING else DownloadTaskState.FAILED,
                downloadedBytes = 0L,
                totalBytes = 0L,
                percent = 0f,
                failure = if (resolving) OfflineFailureReason.NONE else OfflineFailureReason.RESOLVE_FAILED,
                completedAt = item.createdAt
            )
        }
        _downloads.value = result + resolveDownloads
        syncIsland(result)
    }

    /**
     * 把「最需要关注的那条下载」映射成岛状态。
     *
     * 优先级：下载中 > 排队 > 等待网络 > 暂停，保证岛展示的是正在推进的任务；
     * 多任务时用 activeCount 提示还有几条。
     */
    private fun syncIsland(downloads: List<OfflineDownload>) {
        val ctx = appContext ?: return
        val active = downloads.filter { it.state in islandActiveStates }
        if (active.isEmpty()) {
            MiuiIsland.finish(ctx)
            return
        }
        val primary = active.firstOrNull { it.state == DownloadTaskState.DOWNLOADING }
            ?: active.firstOrNull { it.state == DownloadTaskState.QUEUED }
            ?: active.firstOrNull {
                it.state == DownloadTaskState.WAITING_NETWORK || it.state == DownloadTaskState.WAITING_WIFI
            }
            ?: active.first()
        val percent = when {
            primary.percent >= 0f -> primary.percent.roundToInt().coerceIn(0, 100)
            primary.totalBytes > 0L ->
                ((primary.downloadedBytes * 100) / primary.totalBytes).toInt().coerceIn(0, 100)
            else -> 0
        }
        val downloading = primary.state == DownloadTaskState.DOWNLOADING
        val speed = if (downloading) speedTracker.speedOf(primary.item.id) else null
        val remaining = if (downloading && speed != null && speed > 0L &&
            primary.totalBytes > primary.downloadedBytes
        ) {
            MiuiFocusText.formatRemaining((primary.totalBytes - primary.downloadedBytes) / speed)
        } else ""
        val downloadedText = if (primary.totalBytes > 0L) {
            "${OfflineDownloadRules.formatBytes(primary.downloadedBytes)} / " +
                OfflineDownloadRules.formatBytes(primary.totalBytes)
        } else {
            OfflineDownloadRules.formatBytes(primary.downloadedBytes)
        }
        MiuiIsland.sync(
            ctx,
            MiuiIslandState(
                downloadId = primary.item.id,
                title = primary.item.title,
                episode = primary.item.episodeName,
                status = OfflineDownloadRules.statusLabel(primary.state, primary.failure),
                percent = percent,
                speedText = speed?.let { "${OfflineDownloadRules.formatBytes(it)}/s" } ?: "",
                remainingText = remaining,
                downloadedText = downloadedText,
                activeCount = active.size,
                paused = primary.state in setOf(
                    DownloadTaskState.PAUSED,
                    DownloadTaskState.WAITING_NETWORK,
                    DownloadTaskState.WAITING_WIFI
                )
            )
        )
    }
}

/** 按 URL 类型路由到 HLS / 渐进式下载器，并注入该任务的 Referer / User-Agent 请求头。 */
@OptIn(UnstableApi::class)
class OfflineDownloaderFactory(
    private val context: Context,
    private val cache: SimpleCache,
    private val store: OfflineStore
) : DownloaderFactory {
    override fun createDownloader(request: DownloadRequest): Downloader {
        val headers = store.item(request.id)?.headers.orEmpty()
        val httpFactory = DefaultHttpDataSource.Factory().setDefaultRequestProperties(headers)
        val upstream = DefaultDataSource.Factory(context, httpFactory)
        val cacheFactory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstream)
        val mediaItem = request.toMediaItem()
        val isHls = request.mimeType == MimeTypes.APPLICATION_M3U8 ||
            request.uri.toString().substringBefore('?').endsWith(".m3u8") ||
            request.uri.toString().substringBefore('?').endsWith(".m3u")
        return if (isHls) {
            // 官方 HlsDownloader 单连接逐片串行，这类 CDN 按连接限速会慢一个数量级；换并发分片下载器。
            SegmentThrottle.applyPolicy(DownloadPace.fromId(DownloadPreferences(context).downloadPace()))
            ParallelHlsDownloader(request, cache, upstream)
        } else {
            ProgressiveDownloader(mediaItem, cacheFactory)
        }
    }
}
