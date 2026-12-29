package com.maxrave.media3.exoplayer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LongPauseResumeTest {
    @Test
    fun shortPauseDoesNotReloadRemoteOrLocalTracks() {
        assertFalse(
            shouldReloadAfterLongPause(
                isPaused = true,
                pausedAtMs = 1_000L,
                nowMs = 61_000L,
                longPauseThresholdMs = 600_000L,
                isCurrentPlayerReady = true,
                isLocalOrDownloaded = false,
            ),
        )
    }

    @Test
    fun longPauseSkipsReloadForReadyDownloadedTrack() {
        assertFalse(
            shouldReloadAfterLongPause(
                isPaused = true,
                pausedAtMs = 1_000L,
                nowMs = 3_600_000L,
                longPauseThresholdMs = 600_000L,
                isCurrentPlayerReady = true,
                isLocalOrDownloaded = true,
            ),
        )
    }

    @Test
    fun longPauseReloadsDownloadedTrackOnlyIfPlayerNotReady() {
        assertTrue(
            shouldReloadAfterLongPause(
                isPaused = true,
                pausedAtMs = 1_000L,
                nowMs = 3_600_000L,
                longPauseThresholdMs = 600_000L,
                isCurrentPlayerReady = false,
                isLocalOrDownloaded = true,
            ),
        )
    }

    @Test
    fun longPauseReloadsRemoteTrackToRefreshExpiredUrl() {
        assertTrue(
            shouldReloadAfterLongPause(
                isPaused = true,
                pausedAtMs = 1_000L,
                nowMs = 3_600_000L,
                longPauseThresholdMs = 600_000L,
                isCurrentPlayerReady = true,
                isLocalOrDownloaded = false,
            ),
        )
    }

    @Test
    fun replacingTrackClearsLongPauseTimestampWhileSameTrackPreservesIt() {
        assertTrue(shouldClearLongPauseTimestamp(currentMediaId = "OniTNYAn8Is", nextMediaId = "1kHFyMaga7M"))
        assertTrue(shouldClearLongPauseTimestamp(currentMediaId = null, nextMediaId = "1kHFyMaga7M"))
        assertFalse(shouldClearLongPauseTimestamp(currentMediaId = "OniTNYAn8Is", nextMediaId = "OniTNYAn8Is"))
    }
}
