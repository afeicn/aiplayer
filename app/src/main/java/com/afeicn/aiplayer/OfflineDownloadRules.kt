package com.afeicn.aiplayer

import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.offline.Download
import java.security.MessageDigest

/**
 * 离线缓存下载的纯逻辑层：状态机、失败原因分类、重复任务判定、磁盘空间判断、缓存命中选择。
 * 全部不碰 Android 框架（只引用 Media3 的 int 常量，编译期内联），方便纯 JVM 单测。
 */

/** 下载节奏档位（设置页「下载节奏」）：集级并发上限、按站点的分片并发与请求间隙。 */
enum class DownloadPace(val id: String, val label: String, val episodeCap: Int, val segmentsPerHost: Int, val requestGapMs: Long) {
    FAST("fast", "快速", 0, 24, 0L),
    STANDARD("standard", "标准", 2, 6, 120L),
    CONSERVATIVE("conservative", "保守", 1, 2, 500L);

    companion object {
        fun fromId(id: String?): DownloadPace = entries.firstOrNull { it.id == id } ?: STANDARD
    }
}

/** 下载任务的 UI 状态机（获取地址中/排队/下载中/暂停/完成/失败/删除）。 */
enum class DownloadTaskState(val label: String) {
    RESOLVING("获取地址中"),
    QUEUED("排队"),
    DOWNLOADING("下载中"),
    PAUSED("已暂停"),
    WAITING_NETWORK("等待网络"),
    WAITING_WIFI("等待 WiFi"),
    COMPLETED("已完成"),
    FAILED("失败"),
    REMOVED("已删除");

    fun allowedActions(): Set<OfflineAction> = when (this) {
        RESOLVING -> setOf(OfflineAction.DELETE)
        QUEUED -> setOf(OfflineAction.PAUSE, OfflineAction.DELETE)
        DOWNLOADING -> setOf(OfflineAction.PAUSE, OfflineAction.DELETE)
        PAUSED -> setOf(OfflineAction.RESUME, OfflineAction.DELETE)
        WAITING_NETWORK -> setOf(OfflineAction.RESUME, OfflineAction.DELETE)
        WAITING_WIFI -> setOf(OfflineAction.RESUME, OfflineAction.DELETE)
        COMPLETED -> setOf(OfflineAction.DELETE)
        FAILED -> setOf(OfflineAction.RETRY, OfflineAction.DELETE)
        REMOVED -> emptySet()
    }

    /** 状态迁移：非法动作保持原状态（幂等），合法动作落到目标态。 */
    fun transition(action: OfflineAction): DownloadTaskState = when (action) {
        OfflineAction.PAUSE -> if (OfflineAction.PAUSE in allowedActions()) PAUSED else this
        OfflineAction.RESUME -> if (OfflineAction.RESUME in allowedActions()) QUEUED else this
        OfflineAction.RETRY -> if (OfflineAction.RETRY in allowedActions()) QUEUED else this
        OfflineAction.DELETE -> if (OfflineAction.DELETE in allowedActions()) REMOVED else this
    }

    /**
     * 解析结果落地：只有 [RESOLVING]（获取地址中）会被解析结果推进——成功转 [QUEUED]、失败转 [FAILED]；
     * 其余状态保持原状（幂等）。真实解析由后台协程完成，这里只表达状态流转，便于纯 JVM 单测。
     */
    fun afterResolve(success: Boolean): DownloadTaskState = when {
        this == RESOLVING && success -> QUEUED
        this == RESOLVING && !success -> FAILED
        else -> this
    }
}

enum class OfflineAction { PAUSE, RESUME, DELETE, RETRY }

enum class OfflineFailureReason(val label: String) {
    NONE(""),
    RESOLVE_FAILED("获取地址失败"),
    NETWORK("网络断开，请检查网络后重试"),
    LINK_EXPIRED("资源链接失效，请重新搜索"),
    FORMAT_UNSUPPORTED("格式不支持，无法下载"),
    NO_SPACE("磁盘空间不足"),
    UNKNOWN("未知错误")
}

enum class EnqueueResult { STARTED, DUPLICATE, NO_SPACE, INVALID_URL, WAITING_NETWORK }

object OfflineDownloadRules {

    /**
     * 批量操作目标：挑出状态允许 [action] 的任务 id，保持列表顺序。
     * 全部暂停 / 全部开始 / 全部重试共用这条筛选，界面不用各自记哪个状态允许哪个动作。
     */
    fun batchTargets(tasks: List<OfflineDownload>, action: OfflineAction): List<String> =
        tasks.filter { action in it.state.allowedActions() }.map { it.item.id }

    /** 坏地址特征：反斜杠、空白、引号尖括号，或路径里又嵌了一个 scheme。 */
    private val URL_BAD_CHARS = Regex("""[\\\s"'<>]""")

    /**
     * 能不能直接交给下载器。
     * 播放页里的 JS 转义写法（`https:\/\/cdn\/…`）没还原就被拼成 `https://站点\/\/cdn/…`，
     * 这种地址只会反复失败，入队和存量巡检都得挡掉。
     */
    fun isUsableStreamUrl(url: String): Boolean {
        val value = url.trim()
        val lower = value.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if (URL_BAD_CHARS.containsMatchIn(value)) return false
        val rest = value.substringAfter("://")
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isBlank() || '.' !in authority) return false
        return "://" !in rest.substringAfter('/', "")
    }

    /** 一条已落库下载对应的集号（0 表示识别不出来）；链接失效后靠它回详情页找回同一集。 */
    fun episodeIndexOf(item: OfflineItem): Int =
        item.episodeNumber.takeIf { it > 0 }
            ?: EpisodeNaming.episodeNumber(item.episodeName)?.takeIf { it > 0 }
            ?: EpisodeNaming.episodeNumber(item.title)?.takeIf { it > 0 }
            ?: 0

    /** 用 URL 生成稳定下载 id：同一资源重复点复用同一任务，不重复建。 */
    fun downloadIdFor(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(url.trim().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** 重复任务判定：已有下载 id 集合里是否已含该 URL 对应的任务，命中则返回已有 id。 */
    fun findDuplicateId(existingIds: Set<String>, url: String): String? =
        downloadIdFor(url).takeIf { it in existingIds }

    /**
     * 同名判定：下载记录的季已被迁移剥进 [OfflineItem.season]（存的是「某某传」），
     * 来源标题常仍带「第二季」，比对前两边都剥一次季，否则多季剧的回填全部静默失效。
     */
    private fun sameSeries(a: String, b: String): Boolean =
        OfflineLibrary.sameTitle(EpisodeNaming.splitSeason(a).name, EpisodeNaming.splitSeason(b).name)

    /** 海报回填：只给同名且海报为空的条目补上，已有海报不覆盖。 */
    fun patchCover(item: OfflineItem, title: String, cover: String): OfflineItem =
        if (cover.isNotBlank() && item.cover.isBlank() && sameSeries(item.title, title))
            item.copy(cover = cover) else item

    /** 简介回填：只给同名且简介为空的条目补上，已有简介不覆盖。 */
    fun patchBlurb(item: OfflineItem, title: String, blurb: String): OfflineItem =
        if (blurb.isNotBlank() && item.blurb.isBlank() && sameSeries(item.title, title))
            item.copy(blurb = blurb) else item

    /** Media3 [Download] 状态 + 停因 → 本地 UI 状态。 */
    fun mapState(state: Int, stopReason: Int = Download.STOP_REASON_NONE): DownloadTaskState = when (state) {
        Download.STATE_QUEUED -> DownloadTaskState.QUEUED
        Download.STATE_DOWNLOADING -> DownloadTaskState.DOWNLOADING
        Download.STATE_RESTARTING -> DownloadTaskState.DOWNLOADING
        Download.STATE_STOPPED -> when (stopReason) {
            STOP_REASON_WAITING_NETWORK -> DownloadTaskState.WAITING_NETWORK
            STOP_REASON_WAITING_WIFI -> DownloadTaskState.WAITING_WIFI
            STOP_REASON_THROTTLED -> DownloadTaskState.QUEUED
            else -> DownloadTaskState.PAUSED
        }
        Download.STATE_COMPLETED -> DownloadTaskState.COMPLETED
        Download.STATE_FAILED -> DownloadTaskState.FAILED
        else -> DownloadTaskState.FAILED
    }

    /**
     * 网络闸门重估单条任务：返回要设置的新停因，null 表示保持不动。
     *
     * 放行时只恢复因网络被暂停的任务（不碰用户手动暂停）；拦截时只暂停还在排队/下载、
     * 且尚未被设置停因的任务。纯函数，WiFi 恢复后的自动续传规则可直接单测。
     */
    fun networkGateStopReason(state: Int, stopReason: Int, allowed: Boolean): Int? = when {
        allowed && (stopReason == STOP_REASON_WAITING_NETWORK || stopReason == STOP_REASON_WAITING_WIFI) ->
            Download.STOP_REASON_NONE
        !allowed && stopReason == Download.STOP_REASON_NONE &&
            (state == Download.STATE_DOWNLOADING || state == Download.STATE_RESTARTING) ->
            STOP_REASON_WAITING_WIFI
        !allowed && stopReason == Download.STOP_REASON_NONE && state == Download.STATE_QUEUED ->
            STOP_REASON_WAITING_NETWORK
        else -> null
    }

    /** 集级并发闸门的输入：一条活动下载任务的 (id, Media3 状态, 停因)。 */
    data class ThrottleEntry(val id: String, val state: Int, val stopReason: Int)

    /**
     * 集级并发闸门计划：同时活跃（停因 NONE、状态排队/下载/重启）的任务不超过 [cap]。
     * 超出的按输入顺序（FIFO，调用方按入队顺序传入）挂起为 [STOP_REASON_THROTTLED]；
     * 有空位时按同样顺序放行排队任务。用户暂停、网络停因的任务不参与。
     * cap <= 0 表示不限并发：只放行排队任务。返回 (要挂起的 id, 要放行的 id)。
     */
    fun throttlePlan(entries: List<ThrottleEntry>, cap: Int): Pair<List<String>, List<String>> {
        val active = entries.filter {
            it.stopReason == Download.STOP_REASON_NONE &&
                (it.state == Download.STATE_QUEUED || it.state == Download.STATE_DOWNLOADING || it.state == Download.STATE_RESTARTING)
        }
        val queued = entries.filter { it.stopReason == STOP_REASON_THROTTLED }
        if (cap <= 0) return Pair(emptyList(), queued.map { it.id })
        val spare = cap - active.size
        val toRelease = if (spare > 0) queued.take(spare).map { it.id } else emptyList()
        val toThrottle = if (spare < 0) active.drop(cap).map { it.id } else emptyList()
        return Pair(toThrottle, toRelease)
    }

    /** 用户手动暂停（区别于网络闸门造成的等待）。 */
    const val STOP_REASON_PAUSED = 1
    /** 入队即被移动数据闸门拦下，等待网络（WiFi 或开启移动数据开关）。 */
    const val STOP_REASON_WAITING_NETWORK = 2
    /** 下载中切到移动数据被闸门暂停，等待 WiFi。 */
    const val STOP_REASON_WAITING_WIFI = 3
    /** 集级并发闸门挂起：同时下载已达上限，排队等前面的完成（区别于用户手动暂停）。 */
    const val STOP_REASON_THROTTLED = 4

    /**
     * 失败原因分类：遍历异常链，命中 HTTP 状态码（403/404/410）判「链接失效」，
     * IO 磁盘错误判「空间不足」，网络异常判「网络断开」，解析/格式错误判「格式不支持」。
     */
    fun classifyFailure(throwable: Throwable?): OfflineFailureReason {
        if (throwable == null) return OfflineFailureReason.NONE
        val chain = generateSequence(throwable) { it.cause }.toList()
        val text = chain.joinToString(" ") { "${it.javaClass.simpleName} ${it.message.orEmpty()}" }
        return when {
            Regex("""\b(403|404|410)\b""").containsMatchIn(text) -> OfflineFailureReason.LINK_EXPIRED
            Regex("""ENOSPC|No space left|insufficient space|not enough space|空间不足""").containsMatchIn(text) -> OfflineFailureReason.NO_SPACE
            Regex("""UnknownHost|ConnectException|SocketTimeout|SocketException|Connection refused|failed to connect|Network is unreachable|Unable to resolve|ECONN|timed out|timeout""").containsMatchIn(text) -> OfflineFailureReason.NETWORK
            Regex("""UnrecognizedInputFormat|ParserException|did not match|Unsupported|not supported|extractor""").containsMatchIn(text) -> OfflineFailureReason.FORMAT_UNSUPPORTED
            else -> OfflineFailureReason.UNKNOWN
        }
    }

    /** 断点续传判定：已有下载字节且任务仍在非终态（可继续追加而非从头再来）。 */
    fun isResumable(downloadedBytes: Long, state: Int): Boolean =
        downloadedBytes > 0L && state in setOf(
            Download.STATE_QUEUED, Download.STATE_DOWNLOADING,
            Download.STATE_RESTARTING, Download.STATE_STOPPED
        )

    /** 展示文案：进度状态 + 失败原因，特殊处理「因空间不足暂停」。 */
    fun statusLabel(state: DownloadTaskState, failure: OfflineFailureReason): String = when {
        failure == OfflineFailureReason.NO_SPACE &&
            state in setOf(DownloadTaskState.PAUSED, DownloadTaskState.FAILED) -> "因空间不足暂停"
        else -> state.label
    }

    /** 磁盘空间判断：先保证最低可用空间，已知体积再额外留 10% 余量。 */
    fun hasEnoughSpace(
        availableBytes: Long,
        contentLengthBytes: Long,
        minFreeBytes: Long = MIN_FREE_BYTES
    ): Boolean {
        if (availableBytes < minFreeBytes) return false
        if (contentLengthBytes > 0L) return availableBytes >= (contentLengthBytes * 11L) / 10L
        return true
    }

    /** 缓存命中模式（在线/离线两种）：离线用 BLOCK_ON_CACHE，命中不到立刻失败而不是偷跑网络。 */
    fun playbackCacheFlags(offlineOnly: Boolean): Int =
        if (offlineOnly) CacheDataSource.FLAG_BLOCK_ON_CACHE else 0

    /** 离线可播判定：任务完成且进度拉满。 */
    fun isOfflinePlayable(state: Int, percentDownloaded: Float): Boolean =
        state == Download.STATE_COMPLETED && percentDownloaded >= 100f

    const val MIN_FREE_BYTES = 200L * 1024L * 1024L

    /** 可读字节格式化（设置页展示缓存占用）。 */
    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var index = 0
        while (value >= 1024 && index < units.lastIndex) {
            value /= 1024
            index++
        }
        return if (index == 0) "$bytes B" else String.format("%.1f %s", value, units[index])
    }
}
