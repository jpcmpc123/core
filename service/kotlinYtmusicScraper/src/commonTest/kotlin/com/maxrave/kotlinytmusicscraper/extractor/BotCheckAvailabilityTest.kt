package com.maxrave.kotlinytmusicscraper.extractor

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BotCheckAvailabilityTest {
    @Test
    fun botCheckMakesFastPathUnavailableUntilExpiry() {
        val state = DirectAudioFastPathState()
        assertTrue(state.isAvailable(1_000L))
        state.markBotCheck(1_000L, botCheckCooldownMs = 5_000L)
        assertFalse(state.isAvailable(2_000L))
        assertTrue(state.isAvailable(6_000L))
    }
}
