package com.maxrave.domain.data.player

import kotlin.math.abs

enum class VideoModeState {
    AUDIO,
    VIDEO_DIRECT,
    VIDEO_COUNTERPART,
}

/**
 * Pure policy for Spotify-style on-demand Audio <-> Video switching:
 * - Every new track starts strictly in [VideoModeState.AUDIO] (`C.TRACK_TYPE_VIDEO` disabled).
 * - Video switch pill is shown only when the track is already a video or has a paired `counterpartVideoId`.
 * - Switching to/from a counterpart clip with a different duration (e.g. 5:13 <-> 3:40) clamps seek
 *   position safely and suppresses out-of-sync album lyrics when durations diverge > 6s.
 * - Offline or video stream failure cleanly reverts to [VideoModeState.AUDIO].
 */
object VideoModePolicy {
    const val COUNTERPART_LYRICS_SYNC_TOLERANCE_SECONDS = 6

    fun initialModeForNewTrack(): VideoModeState = VideoModeState.AUDIO

    fun canSwitchToVideo(
        isVideoTrack: Boolean,
        counterpartVideoId: String?,
    ): Boolean = isVideoTrack || !counterpartVideoId.isNullOrBlank()

    fun resolveTargetMode(
        isVideoTrack: Boolean,
        counterpartVideoId: String?,
        isOnline: Boolean,
    ): VideoModeState {
        if (!isOnline) return VideoModeState.AUDIO
        if (!counterpartVideoId.isNullOrBlank()) return VideoModeState.VIDEO_COUNTERPART
        if (isVideoTrack) return VideoModeState.VIDEO_DIRECT
        return VideoModeState.AUDIO
    }

    fun resolveTargetVideoId(
        songVideoId: String,
        isVideoTrack: Boolean,
        counterpartVideoId: String?,
    ): String? {
        if (songVideoId.isBlank()) return null
        if (!counterpartVideoId.isNullOrBlank()) return counterpartVideoId
        return if (isVideoTrack) songVideoId else null
    }

    fun mapSeekPositionMs(
        currentPositionMs: Long,
        fromDurationMs: Long,
        toDurationMs: Long,
        sameVideoId: Boolean,
    ): Long {
        val safePos = currentPositionMs.coerceAtLeast(0L)
        if (sameVideoId || toDurationMs <= 0L) return safePos
        val maxSafeTarget = (toDurationMs - 2_000L).coerceAtLeast(0L)
        if (safePos <= maxSafeTarget) return safePos
        return maxSafeTarget
    }

    fun resolveModeAfterVideoFailure(): VideoModeState = VideoModeState.AUDIO

    fun shouldSuppressSyncedLyricsForCounterpart(
        isCounterpartVideoActive: Boolean,
        songDurationSeconds: Int?,
        activeDurationSeconds: Int?,
    ): Boolean {
        if (!isCounterpartVideoActive) return false
        val songDur = songDurationSeconds?.takeIf { it > 0 } ?: return true
        val activeDur = activeDurationSeconds?.takeIf { it > 0 } ?: return true
        return abs(songDur - activeDur) > COUNTERPART_LYRICS_SYNC_TOLERANCE_SECONDS
    }
}
