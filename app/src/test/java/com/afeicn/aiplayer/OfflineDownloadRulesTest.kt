package com.afeicn.aiplayer

import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.offline.Download
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineDownloadRulesTest {

    // ==================== 下载任务状态机 ====================

    @Test
    fun stateMachineAllowsPauseResumeDeleteRetryTransitions() {
        // 排队：可暂停、可删除，不可继续/重试
        assertEquals(
            DownloadTaskState.PAUSED,
            DownloadTaskState.QUEUED.transition(OfflineAction.PAUSE)
        )
        assertEquals(
            DownloadTaskState.REMOVED,
            DownloadTaskState.QUEUED.transition(OfflineAction.DELETE)
        )
        assertEquals(
            DownloadTaskState.QUEUED,
            DownloadTaskState.QUEUED.transition(OfflineAction.RESUME)
        )

        // 下载中：可暂停、可删除
        assertEquals(
            DownloadTaskState.PAUSED,
            DownloadTaskState.DOWNLOADING.transition(OfflineAction.PAUSE)
        )
        assertEquals(
            DownloadTaskState.REMOVED,
            DownloadTaskState.DOWNLOADING.transition(OfflineAction.DELETE)
        )

        // 暂停：可继续、可删除，不可重试
        assertEquals(
            DownloadTaskState.QUEUED,
            DownloadTaskState.PAUSED.transition(OfflineAction.RESUME)
        )
        assertEquals(
            DownloadTaskState.REMOVED,
            DownloadTaskState.PAUSED.transition(OfflineAction.DELETE)
        )
        assertEquals(
            DownloadTaskState.PAUSED,
            DownloadTaskState.PAUSED.transition(OfflineAction.RETRY)
        )

        // 完成：只能删除
        assertEquals(
            DownloadTaskState.REMOVED,
            DownloadTaskState.COMPLETED.transition(OfflineAction.DELETE)
        )
        assertEquals(
            DownloadTaskState.COMPLETED,
            DownloadTaskState.COMPLETED.transition(OfflineAction.PAUSE)
        )

        // 失败：可重试、可删除
        assertEquals(
            DownloadTaskState.QUEUED,
            DownloadTaskState.FAILED.transition(OfflineAction.RETRY)
        )
        assertEquals(
            DownloadTaskState.REMOVED,
            DownloadTaskState.FAILED.transition(OfflineAction.DELETE)
        )

        // 已删除：终态，任何动作都保持已删除
        assertEquals(
            DownloadTaskState.REMOVED,
            DownloadTaskState.REMOVED.transition(OfflineAction.RESUME)
        )
        assertEquals(
            DownloadTaskState.REMOVED,
            DownloadTaskState.REMOVED.transition(OfflineAction.DELETE)
        )
    }

    @Test
    fun stateMachineExposesAllowedActions() {
        assertEquals(
            setOf(OfflineAction.PAUSE, OfflineAction.DELETE),
            DownloadTaskState.QUEUED.allowedActions()
        )
        assertEquals(
            setOf(OfflineAction.RESUME, OfflineAction.DELETE),
            DownloadTaskState.PAUSED.allowedActions()
        )
        assertEquals(
            setOf(OfflineAction.RETRY, OfflineAction.DELETE),
            DownloadTaskState.FAILED.allowedActions()
        )
        assertEquals(
            setOf(OfflineAction.DELETE),
            DownloadTaskState.COMPLETED.allowedActions()
        )
        assertTrue(DownloadTaskState.REMOVED.allowedActions().isEmpty())
    }

    @Test
    fun media3StateMapsToUiState() {
        assertEquals(DownloadTaskState.QUEUED, OfflineDownloadRules.mapState(Download.STATE_QUEUED))
        assertEquals(DownloadTaskState.DOWNLOADING, OfflineDownloadRules.mapState(Download.STATE_DOWNLOADING))
        assertEquals(DownloadTaskState.DOWNLOADING, OfflineDownloadRules.mapState(Download.STATE_RESTARTING))
        assertEquals(DownloadTaskState.PAUSED, OfflineDownloadRules.mapState(Download.STATE_STOPPED))
        assertEquals(DownloadTaskState.COMPLETED, OfflineDownloadRules.mapState(Download.STATE_COMPLETED))
        assertEquals(DownloadTaskState.FAILED, OfflineDownloadRules.mapState(Download.STATE_FAILED))
    }

    @Test
    fun stoppedStateDistinguishesWaitingNetworkFromWaitingWifi() {
        assertEquals(
            DownloadTaskState.WAITING_NETWORK,
            OfflineDownloadRules.mapState(Download.STATE_STOPPED, OfflineDownloadRules.STOP_REASON_WAITING_NETWORK)
        )
        assertEquals(
            DownloadTaskState.WAITING_WIFI,
            OfflineDownloadRules.mapState(Download.STATE_STOPPED, OfflineDownloadRules.STOP_REASON_WAITING_WIFI)
        )
        // 用户手动暂停仍映射为已暂停。
        assertEquals(
            DownloadTaskState.PAUSED,
            OfflineDownloadRules.mapState(Download.STATE_STOPPED, OfflineDownloadRules.STOP_REASON_PAUSED)
        )
    }

    // ==================== 批量操作目标筛选 ====================

    private fun batchTask(id: String, state: DownloadTaskState) = OfflineDownload(
        item = OfflineItem(id = id, title = "把黑夜点燃", url = "https://cdn.example/x.m3u8"),
        state = state, downloadedBytes = 0, totalBytes = 0, percent = 0f,
        failure = OfflineFailureReason.NONE
    )

    @Test
    fun batchTargetsSelectIdsByAllowedAction() {
        val tasks = listOf(
            batchTask("resolving", DownloadTaskState.RESOLVING),
            batchTask("queued", DownloadTaskState.QUEUED),
            batchTask("downloading", DownloadTaskState.DOWNLOADING),
            batchTask("paused", DownloadTaskState.PAUSED),
            batchTask("waiting-net", DownloadTaskState.WAITING_NETWORK),
            batchTask("completed", DownloadTaskState.COMPLETED),
            batchTask("failed", DownloadTaskState.FAILED)
        )
        // 全部暂停只碰排队/下载中；获取地址中的占位任务不可暂停。
        assertEquals(listOf("queued", "downloading"),
            OfflineDownloadRules.batchTargets(tasks, OfflineAction.PAUSE))
        // 全部开始碰已暂停/等待网络；已完成、失败不在其中（失败走重试）。
        assertEquals(listOf("paused", "waiting-net"),
            OfflineDownloadRules.batchTargets(tasks, OfflineAction.RESUME))
        // 全部重试只碰失败。
        assertEquals(listOf("failed"),
            OfflineDownloadRules.batchTargets(tasks, OfflineAction.RETRY))
        assertEquals(emptyList<String>(),
            OfflineDownloadRules.batchTargets(emptyList(), OfflineAction.PAUSE))
    }

    // ==================== 网络闸门自动暂停/恢复 ====================

    @Test
    fun networkGateResumesOnlyTasksPausedByNetwork() {
        // 回到 WiFi：等待网络/等待 WiFi 的任务恢复。
        assertEquals(
            Download.STOP_REASON_NONE,
            OfflineDownloadRules.networkGateStopReason(
                Download.STATE_STOPPED, OfflineDownloadRules.STOP_REASON_WAITING_NETWORK, allowed = true
            )
        )
        assertEquals(
            Download.STOP_REASON_NONE,
            OfflineDownloadRules.networkGateStopReason(
                Download.STATE_STOPPED, OfflineDownloadRules.STOP_REASON_WAITING_WIFI, allowed = true
            )
        )
        // 用户手动暂停不因网络恢复而自动开始；已在跑的任务也不动。
        assertNull(
            OfflineDownloadRules.networkGateStopReason(
                Download.STATE_STOPPED, OfflineDownloadRules.STOP_REASON_PAUSED, allowed = true
            )
        )
        assertNull(
            OfflineDownloadRules.networkGateStopReason(
                Download.STATE_DOWNLOADING, Download.STOP_REASON_NONE, allowed = true
            )
        )
    }

    @Test
    fun networkGatePausesRunningAndQueuedTasksWhenBlocked() {
        assertEquals(
            OfflineDownloadRules.STOP_REASON_WAITING_WIFI,
            OfflineDownloadRules.networkGateStopReason(
                Download.STATE_DOWNLOADING, Download.STOP_REASON_NONE, allowed = false
            )
        )
        assertEquals(
            OfflineDownloadRules.STOP_REASON_WAITING_WIFI,
            OfflineDownloadRules.networkGateStopReason(
                Download.STATE_RESTARTING, Download.STOP_REASON_NONE, allowed = false
            )
        )
        assertEquals(
            OfflineDownloadRules.STOP_REASON_WAITING_NETWORK,
            OfflineDownloadRules.networkGateStopReason(
                Download.STATE_QUEUED, Download.STOP_REASON_NONE, allowed = false
            )
        )
        // 已在等待中、手动暂停的任务保持原状，重复重估不应反复改停因。
        assertNull(
            OfflineDownloadRules.networkGateStopReason(
                Download.STATE_STOPPED, OfflineDownloadRules.STOP_REASON_WAITING_WIFI, allowed = false
            )
        )
        assertNull(
            OfflineDownloadRules.networkGateStopReason(
                Download.STATE_STOPPED, OfflineDownloadRules.STOP_REASON_PAUSED, allowed = false
            )
        )
    }

    /** 闸门重估是幂等的：第一次恢复后，再用同一网络状态重估不应再产生动作。 */
    @Test
    fun networkGateResumeIsIdempotent() {
        val first = OfflineDownloadRules.networkGateStopReason(
            Download.STATE_STOPPED, OfflineDownloadRules.STOP_REASON_WAITING_NETWORK, allowed = true
        )
        assertEquals(Download.STOP_REASON_NONE, first)
        assertNull(
            OfflineDownloadRules.networkGateStopReason(
                Download.STATE_STOPPED, first!!, allowed = true
            )
        )
    }

    // ==================== 失败原因分类 ====================

    @Test
    fun classifyFailureDetectsLinkExpired403And404() {
        assertEquals(
            OfflineFailureReason.LINK_EXPIRED,
            OfflineDownloadRules.classifyFailure(IllegalStateException("Response code: 403"))
        )
        assertEquals(
            OfflineFailureReason.LINK_EXPIRED,
            OfflineDownloadRules.classifyFailure(IllegalStateException("Response code: 404"))
        )
        // 深层 cause 也要能命中
        assertEquals(
            OfflineFailureReason.LINK_EXPIRED,
            OfflineDownloadRules.classifyFailure(Exception("download failed", IllegalStateException("Response code: 410")))
        )
    }

    @Test
    fun classifyFailureDetectsNetworkErrors() {
        assertEquals(
            OfflineFailureReason.NETWORK,
            OfflineDownloadRules.classifyFailure(Exception("java.net.UnknownHostException: unable to resolve host"))
        )
        assertEquals(
            OfflineFailureReason.NETWORK,
            OfflineDownloadRules.classifyFailure(Exception("java.net.SocketTimeoutException: timeout"))
        )
        assertEquals(
            OfflineFailureReason.NETWORK,
            OfflineDownloadRules.classifyFailure(Exception("failed to connect to /1.2.3.4"))
        )
    }

    @Test
    fun classifyFailureDetectsNoSpaceAndFormat() {
        assertEquals(
            OfflineFailureReason.NO_SPACE,
            OfflineDownloadRules.classifyFailure(Exception("ENOSPC: No space left on device"))
        )
        assertEquals(
            OfflineFailureReason.FORMAT_UNSUPPORTED,
            OfflineDownloadRules.classifyFailure(Exception("UnrecognizedInputFormatException: did not match"))
        )
    }

    @Test
    fun classifyFailureReturnsNoneForNullAndUnknownOtherwise() {
        assertEquals(OfflineFailureReason.NONE, OfflineDownloadRules.classifyFailure(null))
        assertEquals(OfflineFailureReason.UNKNOWN, OfflineDownloadRules.classifyFailure(Exception("some random thing")))
    }

    // ==================== 断点续传判定 ====================

    @Test
    fun resumableOnlyWhenBytesExistAndNotTerminal() {
        assertTrue(OfflineDownloadRules.isResumable(1024L, Download.STATE_STOPPED))
        assertTrue(OfflineDownloadRules.isResumable(1024L, Download.STATE_QUEUED))
        assertTrue(OfflineDownloadRules.isResumable(1024L, Download.STATE_DOWNLOADING))
        assertFalse(OfflineDownloadRules.isResumable(0L, Download.STATE_STOPPED))
        assertFalse(OfflineDownloadRules.isResumable(1024L, Download.STATE_COMPLETED))
        assertFalse(OfflineDownloadRules.isResumable(1024L, Download.STATE_FAILED))
    }

    // ==================== 重复任务复用 ====================

    @Test
    fun downloadIdIsStableForSameUrl() {
        val url = "https://example.com/a/b.m3u8?token=1"
        assertEquals(OfflineDownloadRules.downloadIdFor(url), OfflineDownloadRules.downloadIdFor(url))
        assertEquals(64, OfflineDownloadRules.downloadIdFor(url).length)
    }

    @Test
    fun duplicateDetectionReusesExistingTask() {
        val url = "https://example.com/movie/index.m3u8"
        val id = OfflineDownloadRules.downloadIdFor(url)
        val existing = setOf("other-id", id)

        assertEquals(id, OfflineDownloadRules.findDuplicateId(existing, url))
        // 不同 URL 不命中
        assertNull(OfflineDownloadRules.findDuplicateId(existing, "https://example.com/other.m3u8"))
    }

    @Test
    fun duplicateDetectionIgnoresWhitespaceVariation() {
        val base = "https://example.com/movie/index.m3u8"
        assertEquals(
            OfflineDownloadRules.downloadIdFor(base),
            OfflineDownloadRules.downloadIdFor("  $base  ")
        )
    }

    // ==================== 磁盘空间判断 ====================

    @Test
    fun diskSpaceRequiresMinimumFreeWhenSizeUnknown() {
        assertTrue(OfflineDownloadRules.hasEnoughSpace(OfflineDownloadRules.MIN_FREE_BYTES, 0L))
        assertTrue(OfflineDownloadRules.hasEnoughSpace(OfflineDownloadRules.MIN_FREE_BYTES + 1L, 0L))
        assertFalse(OfflineDownloadRules.hasEnoughSpace(OfflineDownloadRules.MIN_FREE_BYTES - 1L, 0L))
        assertFalse(OfflineDownloadRules.hasEnoughSpace(0L, 0L))
    }

    @Test
    fun diskSpaceAddsTenPercentMarginForKnownSize() {
        val content = 1_000_000_000L
        val minimum = OfflineDownloadRules.MIN_FREE_BYTES.coerceAtLeast(content * 11L / 10L)
        assertTrue(OfflineDownloadRules.hasEnoughSpace(minimum, content))
        assertFalse(OfflineDownloadRules.hasEnoughSpace(minimum - 1L, content))
    }

    // ==================== 缓存命中选择（在线/离线） ====================

    @Test
    fun onlinePlaybackUsesNormalCacheLookup() {
        assertEquals(0, OfflineDownloadRules.playbackCacheFlags(offlineOnly = false))
    }

    @Test
    fun offlinePlaybackBlocksOnCache() {
        assertEquals(
            CacheDataSource.FLAG_BLOCK_ON_CACHE,
            OfflineDownloadRules.playbackCacheFlags(offlineOnly = true)
        )
    }

    @Test
    fun offlinePlayableOnlyWhenCompletedAndFullyDownloaded() {
        assertTrue(OfflineDownloadRules.isOfflinePlayable(Download.STATE_COMPLETED, 100f))
        assertFalse(OfflineDownloadRules.isOfflinePlayable(Download.STATE_COMPLETED, 99.9f))
        assertFalse(OfflineDownloadRules.isOfflinePlayable(Download.STATE_DOWNLOADING, 100f))
        assertFalse(OfflineDownloadRules.isOfflinePlayable(Download.STATE_FAILED, 100f))
    }

    // ==================== 状态展示文案 ====================

    @Test
    fun statusLabelSurfacesSpacePaused() {
        assertEquals(
            "因空间不足暂停",
            OfflineDownloadRules.statusLabel(DownloadTaskState.PAUSED, OfflineFailureReason.NO_SPACE)
        )
        assertEquals(
            "因空间不足暂停",
            OfflineDownloadRules.statusLabel(DownloadTaskState.FAILED, OfflineFailureReason.NO_SPACE)
        )
        assertEquals(
            "下载中",
            OfflineDownloadRules.statusLabel(DownloadTaskState.DOWNLOADING, OfflineFailureReason.NONE)
        )
        assertEquals(
            "已暂停",
            OfflineDownloadRules.statusLabel(DownloadTaskState.PAUSED, OfflineFailureReason.NONE)
        )
    }

    // ==================== 获取地址中（RESOLVING）流转 ====================

    @Test
    fun resolvingAfterResolvePromotesToQueuedOrFailed() {
        assertEquals(DownloadTaskState.QUEUED, DownloadTaskState.RESOLVING.afterResolve(true))
        assertEquals(DownloadTaskState.FAILED, DownloadTaskState.RESOLVING.afterResolve(false))
    }

    @Test
    fun afterResolveIsIdempotentForNonResolvingStates() {
        assertEquals(DownloadTaskState.QUEUED, DownloadTaskState.QUEUED.afterResolve(true))
        assertEquals(DownloadTaskState.DOWNLOADING, DownloadTaskState.DOWNLOADING.afterResolve(false))
        assertEquals(DownloadTaskState.COMPLETED, DownloadTaskState.COMPLETED.afterResolve(true))
        assertEquals(DownloadTaskState.FAILED, DownloadTaskState.FAILED.afterResolve(true))
        assertEquals(DownloadTaskState.PAUSED, DownloadTaskState.PAUSED.afterResolve(false))
    }

    @Test
    fun resolvingOnlyAllowsDelete() {
        assertEquals(setOf(OfflineAction.DELETE), DownloadTaskState.RESOLVING.allowedActions())
        // 获取地址中不可暂停/继续/重试，非法动作保持原状。
        assertEquals(DownloadTaskState.RESOLVING, DownloadTaskState.RESOLVING.transition(OfflineAction.PAUSE))
        assertEquals(DownloadTaskState.RESOLVING, DownloadTaskState.RESOLVING.transition(OfflineAction.RESUME))
        assertEquals(DownloadTaskState.RESOLVING, DownloadTaskState.RESOLVING.transition(OfflineAction.RETRY))
        assertEquals(DownloadTaskState.REMOVED, DownloadTaskState.RESOLVING.transition(OfflineAction.DELETE))
    }

    @Test
    fun resolvingStatusLabelSurfacesGetAddressing() {
        assertEquals("获取地址中", OfflineDownloadRules.statusLabel(DownloadTaskState.RESOLVING, OfflineFailureReason.NONE))
    }

    // ==================== 可读字节格式化 ====================

    @Test
    fun formatBytesScalesUnits() {
        assertEquals("0 B", OfflineDownloadRules.formatBytes(0L))
        assertEquals("512 B", OfflineDownloadRules.formatBytes(512L))
        assertEquals("1.0 KB", OfflineDownloadRules.formatBytes(1024L))
        assertEquals("1.5 MB", OfflineDownloadRules.formatBytes((1.5 * 1024 * 1024).toLong()))
    }

    // ==================== 海报回填 ====================

    @Test
    fun patchCoverOnlyFillsBlankSameTitle() {
        val blank = OfflineItem(id = "1", title = "我不是大师", url = "http://a/1.m3u8")
        val patched = OfflineDownloadRules.patchCover(blank, "我不是大师", "http://c/p.jpg")
        assertEquals("http://c/p.jpg", patched.cover)
        // 已有海报不覆盖。
        val filled = blank.copy(cover = "http://c/old.jpg")
        assertEquals("http://c/old.jpg", OfflineDownloadRules.patchCover(filled, "我不是大师", "http://c/new.jpg").cover)
        // 不同名不动。
        val other = OfflineItem(id = "2", title = "庆余年", url = "http://a/2.m3u8")
        assertEquals("", OfflineDownloadRules.patchCover(other, "我不是大师", "http://c/p.jpg").cover)
        // 空海报不写。
        assertEquals("", OfflineDownloadRules.patchCover(blank, "我不是大师", "").cover)
    }

    // ==================== 简介回填 ====================

    @Test
    fun patchBlurbOnlyFillsBlankSameTitle() {
        val blank = OfflineItem(id = "1", title = "我不是大师", url = "http://a/1.m3u8")
        val patched = OfflineDownloadRules.patchBlurb(blank, "我不是大师", "一个关于大师的故事。")
        assertEquals("一个关于大师的故事。", patched.blurb)
        // 已有简介不覆盖。
        val filled = blank.copy(blurb = "旧简介")
        assertEquals("旧简介", OfflineDownloadRules.patchBlurb(filled, "我不是大师", "新简介").blurb)
        // 不同名不动。
        val other = OfflineItem(id = "2", title = "庆余年", url = "http://a/2.m3u8")
        assertEquals("", OfflineDownloadRules.patchBlurb(other, "我不是大师", "新简介").blurb)
        // 空简介不写。
        assertEquals("", OfflineDownloadRules.patchBlurb(blank, "我不是大师", "").blurb)
    }

    @Test
    fun patch_来源标题带季标记也能回填() {
        // 迁移把「第二季」剥进 season（存的是「仙武传」），来源标题常仍带季标记；
        // 两边都剥季再比，否则多季剧的海报/简介回填全部静默失效。
        val blank = OfflineItem(id = "1", title = "仙武传", url = "http://a/1.m3u8", season = 2)
        assertEquals("http://c/p.jpg", OfflineDownloadRules.patchCover(blank, "仙武传 第二季", "http://c/p.jpg").cover)
        assertEquals("两个少年的江湖路。", OfflineDownloadRules.patchBlurb(blank, "仙武传第二季", "两个少年的江湖路。").blurb)
        // 不同季的同名剧也不串：存的是第 2 季，来源是第 1 季时按同名处理（回填只认剧名，季内条目各自同名同补）。
        val s1 = OfflineItem(id = "2", title = "仙武传", url = "http://a/2.m3u8", season = 1)
        assertEquals("http://c/p.jpg", OfflineDownloadRules.patchCover(s1, "仙武传 第一季", "http://c/p.jpg").cover)
    }

    // ==================== 地址形态校验 / 自愈所需的集号 ====================

    @Test
    fun brokenUrlFromJsEscapedPageIsRejected() {
        // 设备上的真实坏记录：站点域名后面又拼了 CDN 域名，斜杠还是网页里的 JS 转义形态。
        assertFalse(
            OfflineDownloadRules.isUsableStreamUrl(
                """https://www.booksru.net\/\/vip.dytt-tvs.com\/20261015\/41334_b9a460fc\/index.m3u8"""
            )
        )
        assertFalse(OfflineDownloadRules.isUsableStreamUrl("""https://cdn.example.com\/v.m3u8"""))
        // 路径里又嵌了一个 scheme：两个地址被拼在一起。
        assertFalse(OfflineDownloadRules.isUsableStreamUrl("https://a.example.com/https://b.example.com/v.m3u8"))
        assertFalse(OfflineDownloadRules.isUsableStreamUrl("https://cdn.example.com/a b/v.m3u8"))
        assertFalse(OfflineDownloadRules.isUsableStreamUrl("/videos/ep1.m3u8"))
        assertFalse(OfflineDownloadRules.isUsableStreamUrl(""))
    }

    @Test
    fun normalStreamUrlsAreAccepted() {
        assertTrue(OfflineDownloadRules.isUsableStreamUrl("https://vip.dytt-tvs.com/20261015/41334_b9a460fc/index.m3u8"))
        assertTrue(OfflineDownloadRules.isUsableStreamUrl("https://cdn.example.com/s.m3u8?token=1&x=y"))
        assertTrue(OfflineDownloadRules.isUsableStreamUrl("https://cdn.example.com:8443/v.mp4"))
        assertTrue(OfflineDownloadRules.isUsableStreamUrl("http://192.168.1.5:8080/a.m3u8"))
    }

    @Test
    fun episodeIndexOfFallsBackFromFieldToNames() {
        val base = OfflineItem(id = "1", title = "把黑夜点燃", url = "https://cdn.example.com/v.m3u8")
        assertEquals(5, OfflineDownloadRules.episodeIndexOf(base.copy(episodeNumber = 5)))
        assertEquals(3, OfflineDownloadRules.episodeIndexOf(base.copy(episodeName = "第3集")))
        assertEquals(7, OfflineDownloadRules.episodeIndexOf(base.copy(title = "某剧 第7集")))
        assertEquals(0, OfflineDownloadRules.episodeIndexOf(base))
    }

    @Test
    fun throttlePlanThrottlesNewestBeyondCap() {
        val entries = listOf(
            OfflineDownloadRules.ThrottleEntry("a", Download.STATE_DOWNLOADING, Download.STOP_REASON_NONE),
            OfflineDownloadRules.ThrottleEntry("b", Download.STATE_QUEUED, Download.STOP_REASON_NONE),
            OfflineDownloadRules.ThrottleEntry("c", Download.STATE_QUEUED, Download.STOP_REASON_NONE)
        )
        val (toThrottle, toRelease) = OfflineDownloadRules.throttlePlan(entries, 2)
        assertEquals(listOf("c"), toThrottle)
        assertTrue(toRelease.isEmpty())
    }

    @Test
    fun throttlePlanReleasesQueuedIntoFreeSlotsInOrder() {
        val entries = listOf(
            OfflineDownloadRules.ThrottleEntry("a", Download.STATE_DOWNLOADING, Download.STOP_REASON_NONE),
            OfflineDownloadRules.ThrottleEntry("b", Download.STATE_STOPPED, OfflineDownloadRules.STOP_REASON_THROTTLED),
            OfflineDownloadRules.ThrottleEntry("c", Download.STATE_STOPPED, OfflineDownloadRules.STOP_REASON_THROTTLED)
        )
        val (toThrottle, toRelease) = OfflineDownloadRules.throttlePlan(entries, 2)
        assertTrue(toThrottle.isEmpty())
        assertEquals(listOf("b"), toRelease)
    }

    @Test
    fun throttlePlanLeavesPausedAndNetworkStoppedAlone() {
        val entries = listOf(
            OfflineDownloadRules.ThrottleEntry("a", Download.STATE_STOPPED, OfflineDownloadRules.STOP_REASON_PAUSED),
            OfflineDownloadRules.ThrottleEntry("b", Download.STATE_STOPPED, OfflineDownloadRules.STOP_REASON_WAITING_NETWORK),
            OfflineDownloadRules.ThrottleEntry("c", Download.STATE_DOWNLOADING, Download.STOP_REASON_NONE)
        )
        val (toThrottle, toRelease) = OfflineDownloadRules.throttlePlan(entries, 1)
        assertTrue(toThrottle.isEmpty())
        assertTrue(toRelease.isEmpty())
    }

    @Test
    fun throttlePlanUnlimitedCapReleasesAllQueued() {
        val entries = listOf(
            OfflineDownloadRules.ThrottleEntry("a", Download.STATE_STOPPED, OfflineDownloadRules.STOP_REASON_THROTTLED),
            OfflineDownloadRules.ThrottleEntry("b", Download.STATE_STOPPED, OfflineDownloadRules.STOP_REASON_THROTTLED)
        )
        val (toThrottle, toRelease) = OfflineDownloadRules.throttlePlan(entries, 0)
        assertTrue(toThrottle.isEmpty())
        assertEquals(listOf("a", "b"), toRelease)
    }

    @Test
    fun downloadPaceFromIdFallsBackToStandard() {
        assertEquals(DownloadPace.STANDARD, DownloadPace.fromId(null))
        assertEquals(DownloadPace.STANDARD, DownloadPace.fromId("bogus"))
        assertEquals(DownloadPace.FAST, DownloadPace.fromId("fast"))
        assertEquals(DownloadPace.CONSERVATIVE, DownloadPace.fromId("conservative"))
    }
}
