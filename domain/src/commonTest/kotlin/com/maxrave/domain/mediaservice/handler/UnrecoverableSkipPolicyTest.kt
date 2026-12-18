package com.maxrave.domain.mediaservice.handler

import com.maxrave.domain.data.player.PlayerConstants
import com.maxrave.domain.data.player.PlayerError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UnrecoverableSkipPolicyTest {
    private fun err(recoverable: Boolean) = PlayerError(403, "ERROR_UNKNOWN", "x", recoverable)

    @Test
    fun skipsUnrecoverableUpToThreeTimesThenStops() {
        val p = UnrecoverableSkipPolicy()
        repeat(3) { assertTrue(p.shouldSkip(err(false), true, PlayerConstants.REPEAT_MODE_OFF)) }
        assertFalse(p.shouldSkip(err(false), true, PlayerConstants.REPEAT_MODE_OFF))
        assertEquals(3, p.consecutiveSkips)
    }

    @Test
    fun resetRestoresBudget() {
        val p = UnrecoverableSkipPolicy()
        repeat(3) { p.shouldSkip(err(false), true, PlayerConstants.REPEAT_MODE_OFF) }
        p.reset()
        assertTrue(p.shouldSkip(err(false), true, PlayerConstants.REPEAT_MODE_OFF))
    }

    @Test
    fun neverSkipsRecoverableNoNextOrRepeatOne() {
        val p = UnrecoverableSkipPolicy()
        assertFalse(p.shouldSkip(err(true), true, PlayerConstants.REPEAT_MODE_OFF))
        assertFalse(p.shouldSkip(err(false), false, PlayerConstants.REPEAT_MODE_OFF))
        assertFalse(p.shouldSkip(err(false), true, PlayerConstants.REPEAT_MODE_ONE))
        assertEquals(0, p.consecutiveSkips)
    }
}
