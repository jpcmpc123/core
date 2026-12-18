package com.maxrave.domain.mediaservice.handler

import com.maxrave.domain.data.player.PlayerConstants
import com.maxrave.domain.data.player.PlayerError

/**
 * Policy deciding whether an unrecoverable [PlayerError] should automatically advance to the next
 * item in the queue, capping consecutive auto-skips so repeated failures halt instead of looping.
 */
class UnrecoverableSkipPolicy(
    private val maxConsecutiveSkips: Int = DEFAULT_MAX_CONSECUTIVE_SKIPS,
) {
    var consecutiveSkips: Int = 0
        private set

    fun shouldSkip(
        error: PlayerError,
        hasNext: Boolean,
        repeatMode: Int,
    ): Boolean {
        if (error.recoverable) return false
        if (!hasNext) return false
        if (repeatMode == PlayerConstants.REPEAT_MODE_ONE) return false
        if (consecutiveSkips >= maxConsecutiveSkips) return false
        consecutiveSkips++
        return true
    }

    fun reset() {
        consecutiveSkips = 0
    }

    companion object {
        const val DEFAULT_MAX_CONSECUTIVE_SKIPS = 3
    }
}
