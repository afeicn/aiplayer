package com.afeicn.aiplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceHealthPolicyTest {

    private val t0 = 1_000_000L

    private fun fail(times: Int, start: SourceHealth = SourceHealth(), now: Long = t0): SourceHealth {
        var health = start
        repeat(times) { health = SourceHealthPolicy.recordFailure(now, health) }
        return health
    }

    @Test
    fun successStartsHealthy() {
        val health = SourceHealthPolicy.recordSuccess(t0)
        assertEquals(0, health.consecutiveFailures)
        assertFalse(SourceHealthPolicy.isCoolingDown(health, t0))
        assertEquals(SourceCooldownTier.ACTIVE, SourceHealthPolicy.tier(health, t0))
    }

    @Test
    fun failuresBelowThresholdHaveNoCooldown() {
        val health = fail(2)
        assertEquals(2, health.consecutiveFailures)
        assertFalse(SourceHealthPolicy.isCoolingDown(health, t0))
        assertEquals(SourceCooldownTier.ACTIVE, SourceHealthPolicy.tier(health, t0))
    }

    @Test
    fun thirdFailureTriggers30MinuteCooldown() {
        val health = fail(3)
        assertEquals(SourceCooldownTier.MINUTES_30, SourceHealthPolicy.tier(health, t0))
        assertTrue(SourceHealthPolicy.isCoolingDown(health, t0))
        assertEquals(t0 + SourceHealthPolicy.COOLDOWN_30MIN_MS, health.cooldownUntil)
    }

    @Test
    fun sixthFailureEscalatesTo24HourCooldown() {
        val health = fail(6)
        assertEquals(SourceCooldownTier.HOURS_24, SourceHealthPolicy.tier(health, t0))
        assertEquals(t0 + SourceHealthPolicy.COOLDOWN_24H_MS, health.cooldownUntil)
    }

    @Test
    fun ninthFailureIsLongTerm() {
        val health = fail(9)
        assertEquals(SourceCooldownTier.LONG_TERM, SourceHealthPolicy.tier(health, t0))
        assertTrue(SourceHealthPolicy.isCoolingDown(health, t0))
    }

    @Test
    fun ninthFailureCooldownIsSevenDays() {
        val health = fail(9)
        assertEquals(t0 + SourceHealthPolicy.COOLDOWN_7D_MS, health.cooldownUntil)
    }

    @Test
    fun longTermCooldownExpiresSoSourceCanRetry() {
        // 曾经 9 次失败是永久冷却：冷却源不参与搜索，就永远攒不到成功清零，自锁死。
        // 改 7 天退避后到期必须能重新参与搜索。
        val health = fail(9)
        assertTrue(SourceHealthPolicy.isCoolingDown(health, t0 + SourceHealthPolicy.COOLDOWN_7D_MS - 1))
        assertFalse(SourceHealthPolicy.isCoolingDown(health, t0 + SourceHealthPolicy.COOLDOWN_7D_MS + 1))
    }

    @Test
    fun tenthFailureStaysOnSevenDayCooldown() {
        val health = fail(10)
        assertEquals(SourceCooldownTier.LONG_TERM, SourceHealthPolicy.tier(health, t0))
        assertEquals(t0 + SourceHealthPolicy.COOLDOWN_7D_MS, health.cooldownUntil)
    }

    @Test
    fun cooldownExpiresAfterDeadline() {
        val health = fail(3)
        val after = t0 + SourceHealthPolicy.COOLDOWN_30MIN_MS + 1
        assertFalse(SourceHealthPolicy.isCoolingDown(health, after))
        assertEquals(SourceCooldownTier.ACTIVE, SourceHealthPolicy.tier(health, after))
    }

    @Test
    fun successResetsConsecutiveFailures() {
        val afterFail = fail(5)
        val recovered = SourceHealthPolicy.recordSuccess(t0 + 1000)
        assertEquals(5, afterFail.consecutiveFailures)
        assertEquals(0, recovered.consecutiveFailures)
        assertFalse(SourceHealthPolicy.isCoolingDown(recovered, t0 + 1000))
    }

    @Test
    fun legacyPermanentCooldownIsMigratedToSevenDays() {
        // 旧版本 9 次失败写 Long.MAX_VALUE：读出来必须折算成「最后一次失败 + 7 天」，否则永久锁死。
        val legacy = SourceHealth(
            consecutiveFailures = 12,
            cooldownUntil = Long.MAX_VALUE,
            lastSuccessAt = t0 - 100_000L,
            lastFailureAt = t0
        )
        assertTrue(SourceHealthPolicy.isCoolingDown(legacy, t0 + 1))
        assertFalse(SourceHealthPolicy.isCoolingDown(legacy, t0 + SourceHealthPolicy.COOLDOWN_7D_MS + 1))
        assertEquals(t0 + SourceHealthPolicy.COOLDOWN_7D_MS, SourceHealthPolicy.migrated(legacy).cooldownUntil)
        assertEquals(
            SourceCooldownTier.ACTIVE,
            SourceHealthPolicy.tier(legacy, t0 + SourceHealthPolicy.COOLDOWN_7D_MS + 1)
        )
    }

    @Test
    fun legacyPermanentCooldownWithoutFailureTimeCountsAsExpired() {
        // 没有失败时间的老数据折算到「纪元 + 7 天」，按真实时间看已经过期，不会再把源锁住。
        val legacy = SourceHealth(consecutiveFailures = 9, cooldownUntil = Long.MAX_VALUE)
        val now = 1_700_000_000_000L
        assertEquals(SourceHealthPolicy.COOLDOWN_7D_MS, SourceHealthPolicy.migrated(legacy).cooldownUntil)
        assertFalse(SourceHealthPolicy.isCoolingDown(legacy, now))
        assertEquals(SourceCooldownTier.ACTIVE, SourceHealthPolicy.tier(legacy, now))
    }

    @Test
    fun recoverClearsEverything() {
        val health = fail(9)
        val recovered = SourceHealthPolicy.recover()
        assertEquals(0, recovered.consecutiveFailures)
        assertEquals(0L, recovered.cooldownUntil)
        assertFalse(SourceHealthPolicy.isCoolingDown(recovered, t0))
        assertEquals(SourceCooldownTier.ACTIVE, SourceHealthPolicy.tier(recovered, t0))
    }
}
