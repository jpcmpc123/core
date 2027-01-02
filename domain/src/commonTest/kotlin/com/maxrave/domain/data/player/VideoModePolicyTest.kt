package com.maxrave.domain.data.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VideoModePolicyTest {
    @Test
    fun `initialModeForNewTrack is always AUDIO`() {
        assertEquals(VideoModeState.AUDIO, VideoModePolicy.initialModeForNewTrack())
    }

    @Test
    fun `canSwitchToVideo enables direct video and song with counterpart`() {
        assertTrue(VideoModePolicy.canSwitchToVideo(isVideoTrack = true, counterpartVideoId = null))
        assertTrue(VideoModePolicy.canSwitchToVideo(isVideoTrack = false, counterpartVideoId = "mv_123"))
        assertFalse(VideoModePolicy.canSwitchToVideo(isVideoTrack = false, counterpartVideoId = null))
        assertFalse(VideoModePolicy.canSwitchToVideo(isVideoTrack = false, counterpartVideoId = "   "))
    }

    @Test
    fun `resolveTargetMode enforces online availability and resolves direct vs counterpart`() {
        assertEquals(
            VideoModeState.AUDIO,
            VideoModePolicy.resolveTargetMode(
                isVideoTrack = true,
                counterpartVideoId = "mv_123",
                isOnline = false,
            ),
        )
        assertEquals(
            VideoModeState.VIDEO_COUNTERPART,
            VideoModePolicy.resolveTargetMode(
                isVideoTrack = false,
                counterpartVideoId = "mv_123",
                isOnline = true,
            ),
        )
        assertEquals(
            VideoModeState.VIDEO_DIRECT,
            VideoModePolicy.resolveTargetMode(
                isVideoTrack = true,
                counterpartVideoId = null,
                isOnline = true,
            ),
        )
        assertEquals(
            VideoModeState.AUDIO,
            VideoModePolicy.resolveTargetMode(
                isVideoTrack = false,
                counterpartVideoId = null,
                isOnline = true,
            ),
        )
        assertEquals(VideoModeState.AUDIO, VideoModePolicy.resolveModeAfterVideoFailure())
    }

    @Test
    fun `resolveTargetVideoId handles direct video and counterpart swap`() {
        assertEquals(
            "mv_456",
            VideoModePolicy.resolveTargetVideoId(
                songVideoId = "song_123",
                isVideoTrack = false,
                counterpartVideoId = "mv_456",
            ),
        )
        assertEquals(
            "vid_789",
            VideoModePolicy.resolveTargetVideoId(
                songVideoId = "vid_789",
                isVideoTrack = true,
                counterpartVideoId = null,
            ),
        )
        assertNull(
            VideoModePolicy.resolveTargetVideoId(
                songVideoId = "song_123",
                isVideoTrack = false,
                counterpartVideoId = null,
            ),
        )
    }

    @Test
    fun `mapSeekPositionMs clamps safely when counterpart duration differs (5m13s to 3m40s)`() {
        assertEquals(
            218_000L,
            VideoModePolicy.mapSeekPositionMs(
                currentPositionMs = 313_000L,
                fromDurationMs = 313_000L,
                toDurationMs = 220_000L,
                sameVideoId = false,
            ),
        )
        assertEquals(
            80_000L,
            VideoModePolicy.mapSeekPositionMs(
                currentPositionMs = 80_000L,
                fromDurationMs = 313_000L,
                toDurationMs = 220_000L,
                sameVideoId = false,
            ),
        )
        assertEquals(
            313_000L,
            VideoModePolicy.mapSeekPositionMs(
                currentPositionMs = 313_000L,
                fromDurationMs = 313_000L,
                toDurationMs = 220_000L,
                sameVideoId = true,
            ),
        )
        assertEquals(
            0L,
            VideoModePolicy.mapSeekPositionMs(
                currentPositionMs = -500L,
                fromDurationMs = 313_000L,
                toDurationMs = 220_000L,
                sameVideoId = false,
            ),
        )
    }

    @Test
    fun `shouldSuppressSyncedLyricsForCounterpart triggers only when counterpart duration differs by more than 6s`() {
        assertTrue(
            VideoModePolicy.shouldSuppressSyncedLyricsForCounterpart(
                isCounterpartVideoActive = true,
                songDurationSeconds = 220,
                activeDurationSeconds = 313,
            ),
        )
        assertFalse(
            VideoModePolicy.shouldSuppressSyncedLyricsForCounterpart(
                isCounterpartVideoActive = true,
                songDurationSeconds = 220,
                activeDurationSeconds = 224,
            ),
        )
        assertFalse(
            VideoModePolicy.shouldSuppressSyncedLyricsForCounterpart(
                isCounterpartVideoActive = false,
                songDurationSeconds = 220,
                activeDurationSeconds = 313,
            ),
        )
    }

    @Test
    fun `PlaybackPowerPolicy disables video track when app is in background`() {
        assertTrue(
            PlaybackPowerPolicy.shouldDisableVideoTrack(
                isPrecache = false,
                watchVideoEnabled = true,
                isAppForeground = false,
            ),
        )
        assertFalse(
            PlaybackPowerPolicy.shouldDisableVideoTrack(
                isPrecache = false,
                watchVideoEnabled = true,
                isAppForeground = true,
            ),
        )
        assertTrue(
            PlaybackPowerPolicy.shouldDisableVideoTrack(
                isPrecache = true,
                watchVideoEnabled = true,
                isAppForeground = true,
            ),
        )
        assertTrue(
            PlaybackPowerPolicy.shouldDisableVideoTrack(
                isPrecache = false,
                watchVideoEnabled = false,
                isAppForeground = true,
            ),
        )
    }
}
