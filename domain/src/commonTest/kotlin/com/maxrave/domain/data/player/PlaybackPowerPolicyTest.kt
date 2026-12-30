package com.maxrave.domain.data.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackPowerPolicyTest {
    @Test
    fun resolveWakeMode_returnsNone_forPlaceholderPrecacheOrPaused() {
        assertEquals(
            PlayerWakeMode.NONE,
            PlaybackPowerPolicy.resolveWakeMode(
                isPrecache = true,
                isPlaceholder = false,
                isPlayingOrBuffering = true,
                isLocalOrDownloaded = false,
            ),
        )
        assertEquals(
            PlayerWakeMode.NONE,
            PlaybackPowerPolicy.resolveWakeMode(
                isPrecache = false,
                isPlaceholder = true,
                isPlayingOrBuffering = true,
                isLocalOrDownloaded = false,
            ),
        )
        assertEquals(
            PlayerWakeMode.NONE,
            PlaybackPowerPolicy.resolveWakeMode(
                isPrecache = false,
                isPlaceholder = false,
                isPlayingOrBuffering = false,
                isLocalOrDownloaded = false,
            ),
        )
    }

    @Test
    fun resolveWakeMode_distinguishesLocalCachedMeteredAndWifiStreaming() {
        assertEquals(
            PlayerWakeMode.LOCAL,
            PlaybackPowerPolicy.resolveWakeMode(
                isPrecache = false,
                isPlaceholder = false,
                isPlayingOrBuffering = true,
                isLocalOrDownloaded = true,
            ),
        )
        assertEquals(
            PlayerWakeMode.LOCAL,
            PlaybackPowerPolicy.resolveWakeMode(
                isPrecache = false,
                isPlaceholder = false,
                isPlayingOrBuffering = true,
                isLocalOrDownloaded = false,
                isFullyInPlayerCache = true,
                isMeteredNetwork = false,
            ),
        )
        assertEquals(
            PlayerWakeMode.LOCAL,
            PlaybackPowerPolicy.resolveWakeMode(
                isPrecache = false,
                isPlaceholder = false,
                isPlayingOrBuffering = true,
                isLocalOrDownloaded = false,
                isFullyInPlayerCache = false,
                isMeteredNetwork = true,
            ),
        )
        assertEquals(
            PlayerWakeMode.NETWORK,
            PlaybackPowerPolicy.resolveWakeMode(
                isPrecache = false,
                isPlaceholder = false,
                isPlayingOrBuffering = true,
                isLocalOrDownloaded = false,
                isFullyInPlayerCache = false,
                isMeteredNetwork = false,
            ),
        )
    }

    @Test
    fun shouldDisableVideoTrack_disablesForAudioOnlyAndPrecache() {
        assertTrue(PlaybackPowerPolicy.shouldDisableVideoTrack(isPrecache = true, watchVideoEnabled = true))
        assertTrue(PlaybackPowerPolicy.shouldDisableVideoTrack(isPrecache = true, watchVideoEnabled = false))
        assertTrue(PlaybackPowerPolicy.shouldDisableVideoTrack(isPrecache = false, watchVideoEnabled = false))
        assertFalse(PlaybackPowerPolicy.shouldDisableVideoTrack(isPrecache = false, watchVideoEnabled = true))
    }

    @Test
    fun shouldAbortStalledBuffering_handlesInitialAndPostWatchdogStalls() {
        // Below threshold -> never abort
        assertFalse(
            PlaybackPowerPolicy.shouldAbortStalledBuffering(
                bufferingElapsedMs = 34_999L,
                trackHasPlayed = false,
                watchdogFireCount = 0,
                watchdogMaxFires = 2,
            ),
        )
        // Initial load stuck >= 35s -> abort
        assertTrue(
            PlaybackPowerPolicy.shouldAbortStalledBuffering(
                bufferingElapsedMs = 35_000L,
                trackHasPlayed = false,
                watchdogFireCount = 0,
                watchdogMaxFires = 2,
            ),
        )
        // Mid-track with watchdog retries still left -> let watchdog handle first
        assertFalse(
            PlaybackPowerPolicy.shouldAbortStalledBuffering(
                bufferingElapsedMs = 35_000L,
                trackHasPlayed = true,
                watchdogFireCount = 1,
                watchdogMaxFires = 2,
            ),
        )
        // Mid-track after watchdog retries exhausted -> abort
        assertTrue(
            PlaybackPowerPolicy.shouldAbortStalledBuffering(
                bufferingElapsedMs = 35_000L,
                trackHasPlayed = true,
                watchdogFireCount = 2,
                watchdogMaxFires = 2,
            ),
        )
    }
}
