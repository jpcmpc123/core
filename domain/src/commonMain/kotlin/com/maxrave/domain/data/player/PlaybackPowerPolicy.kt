package com.maxrave.domain.data.player

/**
 * Pure power, wake-lock, buffering-timeout, and video-track gating policies for Android playback.
 *
 * Lives in `:domain` (`commonMain`) so all state transitions are covered by fast JVM unit tests
 * without requiring Android/aapt2 toolchains.
 */
enum class PlayerWakeMode {
    NONE,
    LOCAL,
    NETWORK,
}

object PlaybackPowerPolicy {
    /** Hard ceiling for continuous `STATE_BUFFERING` with `playWhenReady = true` before aborting. */
    const val BUFFERING_HARD_TIMEOUT_MS: Long = 35_000L

    /** Background idle-pause window (7 minutes) before detaching foreground and releasing precaches. */
    const val IDLE_PAUSE_TIMEOUT_MS: Long = 7 * 60_000L

    /**
     * Resolves the minimum Media3 wake mode required for a player instance:
     * - Placeholders, precache players, and paused/stopped/errored players use [PlayerWakeMode.NONE]
     *   so neither `ExoPlayer:WakeLockManager` nor `wifi_full_lock` is held.
     * - Active local/downloaded playback, tracks already 100% in `PLAYER_CACHE`, or active playback
     *   over metered cellular (4G) networks uses [PlayerWakeMode.LOCAL] (CPU wake only, no `WifiLock`).
     * - Active remote streaming over unmetered Wi-Fi uses [PlayerWakeMode.NETWORK].
     */
    fun resolveWakeMode(
        isPrecache: Boolean,
        isPlaceholder: Boolean,
        isPlayingOrBuffering: Boolean,
        isLocalOrDownloaded: Boolean,
        isFullyInPlayerCache: Boolean = false,
        isMeteredNetwork: Boolean = false,
    ): PlayerWakeMode {
        if (isPlaceholder || isPrecache || !isPlayingOrBuffering) {
            return PlayerWakeMode.NONE
        }
        return if (isLocalOrDownloaded || isFullyInPlayerCache || isMeteredNetwork) {
            PlayerWakeMode.LOCAL
        } else {
            PlayerWakeMode.NETWORK
        }
    }

    /**
     * Disables `C.TRACK_TYPE_VIDEO` on precache players and whenever `watchVideoEnabled` is false
     * so muxed/fallback streams never spin up a hardware video `MediaCodec` in audio-only mode.
     */
    fun shouldDisableVideoTrack(
        isPrecache: Boolean,
        watchVideoEnabled: Boolean,
        isAppForeground: Boolean = true,
    ): Boolean = isPrecache || !watchVideoEnabled || !isAppForeground

    /**
     * True when a player stuck in `STATE_BUFFERING` with `playWhenReady = true` must be stopped
     * and stripped of wake locks rather than holding `WakeLockManager` + `wifi_full_lock` forever:
     * - Initial load stall (`!trackHasPlayed`) exceeding [hardTimeoutMs], OR
     * - Mid-track stall after the stall watchdog has exhausted its retry budget
     *   (`watchdogFireCount >= watchdogMaxFires`) exceeding [hardTimeoutMs].
     */
    fun shouldAbortStalledBuffering(
        bufferingElapsedMs: Long,
        trackHasPlayed: Boolean,
        watchdogFireCount: Int,
        watchdogMaxFires: Int,
        hardTimeoutMs: Long = BUFFERING_HARD_TIMEOUT_MS,
    ): Boolean {
        if (bufferingElapsedMs < hardTimeoutMs) return false
        return !trackHasPlayed || watchdogFireCount >= watchdogMaxFires
    }
}
