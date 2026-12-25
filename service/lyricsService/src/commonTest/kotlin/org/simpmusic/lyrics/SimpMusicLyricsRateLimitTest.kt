package org.simpmusic.lyrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SimpMusicLyricsRateLimitTest {
    @Test
    fun parsesRetryAfterHeaderWithBoundsAndDefaultFallback() {
        assertEquals(DEFAULT_RATE_LIMIT_COOLDOWN_MS, parseRetryAfterCooldownMs(null))
        assertEquals(DEFAULT_RATE_LIMIT_COOLDOWN_MS, parseRetryAfterCooldownMs("invalid"))
        assertEquals(DEFAULT_RATE_LIMIT_COOLDOWN_MS, parseRetryAfterCooldownMs("0"))
        assertEquals(MIN_RATE_LIMIT_COOLDOWN_MS, parseRetryAfterCooldownMs("2"))
        assertEquals(30_000L, parseRetryAfterCooldownMs("30"))
        assertEquals(MAX_RATE_LIMIT_COOLDOWN_MS, parseRetryAfterCooldownMs("600"))
    }

    @Test
    fun cooldownBlocksRequestsUntilClockExpiresOrCleared() {
        var nowMs = 1_000L
        val cooldown = RateLimitCooldown(clockMs = { nowMs })

        assertFalse(cooldown.isCoolingDown())
        assertEquals(0L, cooldown.remainingMs())

        assertEquals(45_000L, cooldown.activate(null))
        assertTrue(cooldown.isCoolingDown())
        assertEquals(45_000L, cooldown.remainingMs())

        nowMs += 44_999L
        assertTrue(cooldown.isCoolingDown())
        assertEquals(1L, cooldown.remainingMs())

        nowMs += 1L
        assertFalse(cooldown.isCoolingDown())
        assertEquals(0L, cooldown.remainingMs())

        assertEquals(20_000L, cooldown.activate("20"))
        assertTrue(cooldown.isCoolingDown())
        cooldown.clear()
        assertFalse(cooldown.isCoolingDown())
    }
}
