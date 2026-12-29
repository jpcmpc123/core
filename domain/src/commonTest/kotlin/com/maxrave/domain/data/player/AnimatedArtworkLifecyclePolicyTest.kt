package com.maxrave.domain.data.player

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnimatedArtworkLifecyclePolicyTest {
    @Test
    fun canPrepareOrPlay_blocksBackgroundTrackChanges() {
        assertFalse(
            AnimatedArtworkLifecyclePolicy.canPrepareOrPlay(
                isAppForeground = false,
                url = "https://mvod.itunes.apple.com/track-b.m3u8",
            ),
        )
        assertFalse(
            AnimatedArtworkLifecyclePolicy.canPrepareOrPlay(
                isAppForeground = true,
                url = "   ",
            ),
        )
        assertFalse(
            AnimatedArtworkLifecyclePolicy.canPrepareOrPlay(
                isAppForeground = true,
                url = null,
            ),
        )
        assertTrue(
            AnimatedArtworkLifecyclePolicy.canPrepareOrPlay(
                isAppForeground = true,
                url = "https://mvod.itunes.apple.com/track-b.m3u8",
            ),
        )
    }

    @Test
    fun shouldReattachOnStart_reattachesLatestUrlWhenWakingScreen() {
        assertTrue(
            AnimatedArtworkLifecyclePolicy.shouldReattachOnStart(
                isAppForeground = true,
                url = "https://mvod.itunes.apple.com/track-b.m3u8",
            ),
        )
        assertFalse(
            AnimatedArtworkLifecyclePolicy.shouldReattachOnStart(
                isAppForeground = false,
                url = "https://mvod.itunes.apple.com/track-b.m3u8",
            ),
        )
        assertFalse(
            AnimatedArtworkLifecyclePolicy.shouldReattachOnStart(
                isAppForeground = true,
                url = null,
            ),
        )
    }
}
