package com.afeicn.aiplayer

import org.junit.Assert.*
import org.junit.Test

class PlaybackProgressRulesTest {
    @Test fun positionKeyIsScopedToExactUri() {
        assertEquals("pos:https://example.org/a.m3u8", PlaybackProgressRules.positionKey("https://example.org/a.m3u8"))
        assertNotEquals(
            PlaybackProgressRules.positionKey("https://example.org/a.m3u8"),
            PlaybackProgressRules.positionKey("https://example.org/b.m3u8")
        )
    }

    @Test fun reopeningCurrentMediaUsesLiveBackgroundPosition() {
        assertEquals(139_000L, PlaybackProgressRules.resumePosition(true, 139_000, 120_000))
    }
    @Test fun backwardSeekKeepsLatestPositionRatherThanFurthestPosition() {
        assertEquals(120_000L, PlaybackProgressRules.resumePosition(true, 120_000, 139_000))
    }
    @Test fun differentMediaUsesItsOwnSavedPosition() {
        assertEquals(120_000L, PlaybackProgressRules.resumePosition(false, 900_000, 120_000))
        assertEquals(0L, PlaybackProgressRules.resumePosition(false, 900_000, -1))
    }
    @Test fun switchingOrClearingQueueSavesOutgoingItemOnly() {
        assertTrue(PlaybackProgressRules.saveOutgoing("a", "b"))
        assertTrue(PlaybackProgressRules.saveOutgoing("a", null))
        assertFalse(PlaybackProgressRules.saveOutgoing("a", "a"))
        assertFalse(PlaybackProgressRules.saveOutgoing(null, "b"))
    }

    // 离线队列起点：下载了 11–24 集、上次播到第 17 集 → 必须落在第 17 集，
    // 不能回到「第一条有断点记录」的第 11 集（老逻辑的 bug）。
    private val downloaded11to24 = (11..24).toList()

    @Test fun offlineQueueStartsAtRecordedEpisodeNotFirstWatched() {
        val positions = downloaded11to24.map { if (it <= 17) 60_000L else 0L }
        assertEquals(6, PlaybackProgressRules.offlineResumeIndex(downloaded11to24, 17, positions))
    }

    @Test fun offlineQueueFallsBackToNearestDownloadedBeforeRecord() {
        // 记录停在第 17 集，但只下载到 14 集：退到已下载里最靠前它的那一集。
        val downloaded = (11..14).toList()
        assertEquals(3, PlaybackProgressRules.offlineResumeIndex(downloaded, 17, downloaded.map { 0L }))
    }

    @Test fun offlineQueueWithoutEpisodeRecordUsesFirstPositionedEpisode() {
        val numbers = (11..14).toList()
        val positions = listOf(0L, 0L, 90_000L, 45_000L)
        assertEquals(2, PlaybackProgressRules.offlineResumeIndex(numbers, 0, positions))
    }

    @Test fun offlineQueueRecordBeforeDownloadedRangeUsesPositionFallback() {
        // 记录在第 5 集（在线看的），下载的是 11–24：都对不上，退回断点兜底。
        val positions = (11..24).map { if (it == 13) 30_000L else 0L }
        assertEquals(2, PlaybackProgressRules.offlineResumeIndex((11..24).toList(), 5, positions))
    }

    @Test fun offlineQueueEmptyStoreStartsAtFirstEpisode() {
        assertEquals(0, PlaybackProgressRules.offlineResumeIndex(downloaded11to24, 0, downloaded11to24.map { 0L }))
    }

    @Test fun offlineQueueStartsAtNearestLaterEpisodeWhenRecordAndEarlierOnesAreMissing() {
        // 真机事故：记录在第 11 集，队列一时只剩 15–20（下载库判定未稳）、也没有断点：
        // 取离记录最近的第 15 集，而不是退回队头从头看。
        val numbers = (15..20).toList()
        assertEquals(0, PlaybackProgressRules.offlineResumeIndex(numbers, 11, numbers.map { 0L }))
    }

    @Test fun offlineQueueMissingEpisodeInQueueStillUsesPositionedEpisodeFirst() {
        // 断点优先于「就近更新的集」：队列 12–15 里第 14 集有断点，就起播第 14 集。
        val numbers = (12..15).toList()
        val positions = listOf(0L, 0L, 30_000L, 0L)
        assertEquals(2, PlaybackProgressRules.offlineResumeIndex(numbers, 11, positions))
    }

    // 在线续播选集：源集数滞后于进度时不退回第 1 集。
    @Test fun onlineResumeMissingTargetUsesNearestLaterEpisode() {
        val indexes = (1..10).toList() + (13..20).toList()
        assertEquals(13, PlaybackProgressRules.resumeEpisodeOrNearest(indexes, 12))
        assertEquals(7, PlaybackProgressRules.resumeEpisodeOrNearest(indexes, 7))
    }

    @Test fun onlineResumeWithoutLaterEpisodeUsesLatestAvailable() {
        assertEquals(10, PlaybackProgressRules.resumeEpisodeOrNearest((1..10).toList(), 15))
    }

    @Test fun onlineResumeWithoutRecordStartsAtEarliestAvailable() {
        assertEquals(2, PlaybackProgressRules.resumeEpisodeOrNearest((2..10).toList(), 0))
        assertEquals(3, PlaybackProgressRules.resumeEpisodeOrNearest(listOf(3, 5), 0))
    }

    @Test fun onlineResumeEmptyEpisodeListIsNull() {
        assertNull(PlaybackProgressRules.resumeEpisodeOrNearest(emptyList(), 5))
    }

    @Test fun 断点推断看到第几集取有断点的最大集号() {
        val numbers = listOf<Int?>(1, 2, 3, 4, 5, 6)
        val positions = listOf(2_622_000L, 2_572_000L, 2_560_000L, 0L, 1_723_000L, 0L)
        assertEquals(5, PlaybackProgressRules.inferredEpisodeFromPositions(numbers, positions))
        // 断点太短（刚点开就退出）不算看过。
        assertEquals(0, PlaybackProgressRules.inferredEpisodeFromPositions(listOf<Int?>(1, 2), listOf(2_000L, 4_000L)))
        // 集号未解析的条目跳过。
        assertEquals(2, PlaybackProgressRules.inferredEpisodeFromPositions(listOf<Int?>(null, 2), listOf(90_000L, 90_000L)))
        assertEquals(0, PlaybackProgressRules.inferredEpisodeFromPositions(emptyList(), emptyList()))
    }

    @Test fun 集号记录被覆盖成一才用断点校正() {
        // 真机事故：记录 1、断点显示看到第 5 集。
        assertEquals(5, PlaybackProgressRules.repairedEpisode(1, 5))
        assertEquals(5, PlaybackProgressRules.repairedEpisode(0, 5))
        // 记录已经更靠后时不信断点：断点没有时效，回看会把旧断点顶成新进度。
        assertEquals(8, PlaybackProgressRules.repairedEpisode(8, 5))
        // 断点只到第 1 集时不校正。
        assertEquals(1, PlaybackProgressRules.repairedEpisode(1, 1))
        assertEquals(1, PlaybackProgressRules.repairedEpisode(1, 0))
    }

    @Test fun offlineQueueToleratesUnresolvedEpisodeNumbers() {
        val numbers = listOf(null, null, 13, null)
        val positions = listOf(90_000L, 0L, 0L, 0L)
        assertEquals(2, PlaybackProgressRules.offlineResumeIndex(numbers, 13, positions))
        assertEquals(0, PlaybackProgressRules.offlineResumeIndex(numbers, 0, positions))
    }
}
