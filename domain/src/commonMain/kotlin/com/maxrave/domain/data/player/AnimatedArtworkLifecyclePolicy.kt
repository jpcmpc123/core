package com.maxrave.domain.data.player

/**
 * Pure lifecycle gating policy for animated artwork / Canvas video hosts.
 *
 * Prevents background track transitions while the screen is off (`ON_STOP`) from re-arming or
 * starting a hardware video `MediaCodec`, while ensuring `ON_START` re-attaches the latest URL
 * cleanly when the user wakes the screen with `NowPlayingScreen` still open.
 */
object AnimatedArtworkLifecyclePolicy {
    fun canPrepareOrPlay(
        isAppForeground: Boolean,
        url: String?,
    ): Boolean = isAppForeground && !url.isNullOrBlank()

    fun shouldReattachOnStart(
        isAppForeground: Boolean,
        url: String?,
    ): Boolean = isAppForeground && !url.isNullOrBlank()
}
