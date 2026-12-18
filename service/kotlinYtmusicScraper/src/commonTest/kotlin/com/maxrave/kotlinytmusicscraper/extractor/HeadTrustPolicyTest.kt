package com.maxrave.kotlinytmusicscraper.extractor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HeadTrustPolicyTest {
    private val min = 60_000L
    private var now = 1_000_000L
    private val policy = HeadTrustPolicy(nowMs = { now })

    @Test
    fun singleHeadOkTrustsBeforeAnyRejection() {
        assertFalse(policy.canSkipHead("a"))
        policy.onHeadOk()
        assertTrue(policy.canSkipHead("a"))
    }

    @Test
    fun trustExpiresAfterWindow() {
        policy.onHeadOk()
        now += 5 * min + 1
        assertFalse(policy.canSkipHead("a"))
    }

    @Test
    fun singleHeadOkAfterRejectionDoesNotRestoreSkip() {
        policy.onHeadOk()
        policy.onSkippedStreamRejected("a")
        assertFalse(policy.canSkipHead("b"))
        now += 11 * min
        policy.onHeadOk()
        assertFalse(policy.canSkipHead("b"))
    }

    @Test
    fun skipReturnsOnlyAfterStreakAndCooldown() {
        policy.onSkippedStreamRejected("a")
        repeat(5) { policy.onHeadOk() } // streak met, cooldown (10m) not elapsed
        assertFalse(policy.canSkipHead("b"))
        now += 10 * min
        policy.onHeadOk() // both conditions now hold
        assertTrue(policy.canSkipHead("b"))
    }

    @Test
    fun streakNeedsFiveWhenCooldownAlreadyElapsed() {
        policy.onSkippedStreamRejected("a")
        now += 10 * min
        repeat(4) { policy.onHeadOk() }
        assertFalse(policy.canSkipHead("b"))
        policy.onHeadOk()
        assertTrue(policy.canSkipHead("b"))
    }

    @Test
    fun failedHeadResetsStreak() {
        policy.onSkippedStreamRejected("a")
        now += 10 * min
        repeat(4) { policy.onHeadOk() }
        policy.onHeadFailed()
        policy.onHeadOk()
        assertFalse(policy.canSkipHead("b"))
        repeat(4) { policy.onHeadOk() }
        assertTrue(policy.canSkipHead("b"))
    }

    @Test
    fun rejectedVideoNeverSkipsHeadEvenWhenTierTrusted() {
        policy.onHeadOk()
        policy.noteRejected("bad")
        assertFalse(policy.canSkipHead("bad"))
        assertTrue(policy.canSkipHead("other"))
    }

    @Test
    fun cooldownEscalatesAndIsCapped() {
        // 1st rejection: 10 min
        policy.onSkippedStreamRejected("a")
        now += 10 * min - 1
        repeat(5) { policy.onHeadOk() }
        assertFalse(policy.canSkipHead("x"))
        now += 1
        policy.onHeadOk()
        assertTrue(policy.canSkipHead("x"))
        // 2nd rejection soon after: 20 min
        policy.onSkippedStreamRejected("b")
        now += 20 * min - 1
        repeat(5) { policy.onHeadOk() }
        assertFalse(policy.canSkipHead("x"))
        now += 1
        policy.onHeadOk()
        assertTrue(policy.canSkipHead("x"))
        // 3rd and 4th: capped at 30 min
        policy.onSkippedStreamRejected("c")
        now += 30 * min - 1
        repeat(5) { policy.onHeadOk() }
        assertFalse(policy.canSkipHead("x"))
        now += 1
        policy.onHeadOk()
        assertTrue(policy.canSkipHead("x"))
        policy.onSkippedStreamRejected("d")
        now += 30 * min
        repeat(5) { policy.onHeadOk() }
        assertTrue(policy.canSkipHead("x"))
    }

    @Test
    fun streakResetsAfterQuietPeriod() {
        policy.onSkippedStreamRejected("a")
        policy.onSkippedStreamRejected("b") // streak 2 -> 20 min
        now += 61 * min
        policy.onSkippedStreamRejected("c") // quiet for > 60 min -> back to 10 min
        now += 10 * min
        repeat(5) { policy.onHeadOk() }
        assertTrue(policy.canSkipHead("x"))
    }

    @Test
    fun resetClearsEverything() {
        policy.onHeadOk()
        policy.onSkippedStreamRejected("a")
        policy.reset()
        assertEquals(false, policy.canSkipHead("a"))
        policy.onHeadOk()
        assertTrue(policy.canSkipHead("a"))
    }

    @Test
    fun rejectedIdSetIsBounded() {
        val small = HeadTrustPolicy(maxRejectedIds = 2, nowMs = { now })
        small.onHeadOk()
        small.noteRejected("1")
        small.noteRejected("2")
        small.noteRejected("3")
        assertTrue(small.canSkipHead("1")) // evicted
        assertFalse(small.canSkipHead("3"))
    }
}
