package com.afeicn.aiplayer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 源级内容红线的阈值判定（纯函数，不碰 prefs）。 */
class SourceContentPolicyTest {

    @Test
    fun `样本不足时不判红线`() {
        // 一次搜索就几条结果，正常源也可能一条不适宜，不足以说明整库
        assertFalse(SourceContentPolicy.shouldTakeOffline(returned = 3, blocked = 3))
        assertFalse(SourceContentPolicy.shouldTakeOffline(returned = 5, blocked = 5))
    }

    @Test
    fun `样本够且占比过半判红线`() {
        assertTrue(SourceContentPolicy.shouldTakeOffline(returned = 6, blocked = 3))
        assertTrue(SourceContentPolicy.shouldTakeOffline(returned = 20, blocked = 12))
    }

    @Test
    fun `占比不过半不判红线`() {
        assertFalse(SourceContentPolicy.shouldTakeOffline(returned = 10, blocked = 4))
        assertFalse(SourceContentPolicy.shouldTakeOffline(returned = 6, blocked = 2))
    }

    @Test
    fun `拦截绝对数够高时不看占比`() {
        assertTrue(SourceContentPolicy.shouldTakeOffline(returned = 60, blocked = 10))
        assertFalse(SourceContentPolicy.shouldTakeOffline(returned = 60, blocked = 9))
    }
}
