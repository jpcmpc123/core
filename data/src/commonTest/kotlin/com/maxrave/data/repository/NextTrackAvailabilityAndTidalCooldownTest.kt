package com.maxrave.data.repository

import com.maxrave.data.mediaservice.computeNextTrackAvailable
import com.maxrave.domain.data.player.PlayerConstants
import com.maxrave.domain.mediaservice.handler.QueueData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NextTrackAvailabilityAndTidalCooldownTest {
    @Test
    fun `next button stays enabled when player temporarily holds only current item during queue load`() {
        val trackIds = List(71) { idx -> "track_$idx" }

        assertTrue(
            computeNextTrackAvailable(
                hasPlayerNextMediaItem = false,
                previousNextAvailable = false,
                queueState = QueueData.StateSource.STATE_CREATED,
                repeatMode = PlayerConstants.REPEAT_MODE_OFF,
                currentMediaId = "track_0",
                trackIds = trackIds,
                playerMediaItemCount = 1,
            ),
        )
    }

    @Test
    fun `next button stays enabled across updateCatalog clearing trackIds under STATE_INITIALIZING`() {
        assertTrue(
            computeNextTrackAvailable(
                hasPlayerNextMediaItem = false,
                previousNextAvailable = true,
                queueState = QueueData.StateSource.STATE_INITIALIZING,
                repeatMode = PlayerConstants.REPEAT_MODE_OFF,
                currentMediaId = "track_0",
                trackIds = emptyList(),
                playerMediaItemCount = 1,
            ),
        )
    }

    @Test
    fun `next button disables on final playlist track when repeat is off`() {
        val trackIds = listOf("track_0", "track_1", "track_2")

        assertFalse(
            computeNextTrackAvailable(
                hasPlayerNextMediaItem = false,
                previousNextAvailable = true,
                queueState = QueueData.StateSource.STATE_INITIALIZED,
                repeatMode = PlayerConstants.REPEAT_MODE_OFF,
                currentMediaId = "track_2",
                trackIds = trackIds,
                playerMediaItemCount = 3,
            ),
        )
        assertFalse(
            computeNextTrackAvailable(
                hasPlayerNextMediaItem = false,
                previousNextAvailable = false,
                queueState = QueueData.StateSource.STATE_CREATED,
                repeatMode = PlayerConstants.REPEAT_MODE_OFF,
                currentMediaId = "track_2",
                trackIds = trackIds,
                playerMediaItemCount = 1,
            ),
        )
    }

    @Test
    fun `next button stays enabled under Repeat All`() {
        assertTrue(
            computeNextTrackAvailable(
                hasPlayerNextMediaItem = false,
                previousNextAvailable = false,
                queueState = QueueData.StateSource.STATE_INITIALIZED,
                repeatMode = PlayerConstants.REPEAT_MODE_ALL,
                currentMediaId = "track_2",
                trackIds = listOf("track_0", "track_1", "track_2"),
                playerMediaItemCount = 3,
            ),
        )
    }

    @Test
    fun `persisted tidal 429 cooldown survives restart until expiry`() {
        val nowMs = 1_700_000_000_000L
        val encoded = formatTidal429State(untilEpochMs = nowMs + 450_000L, streak = 3)

        val restored = parseTidal429State(encoded, nowEpochMs = nowMs + 100_000L)
        assertEquals(350_000L to 3, restored)

        assertNull(parseTidal429State(encoded, nowEpochMs = nowMs + 450_000L))
        assertNull(parseTidal429State(encoded, nowEpochMs = nowMs + 500_000L))
        assertNull(parseTidal429State(null, nowEpochMs = nowMs))
        assertNull(parseTidal429State("bad_value", nowEpochMs = nowMs))
        assertEquals(1800, computeTidal429CooldownSeconds(3))
    }

    @Test
    fun `single-shot hardware recovery covers reclaimed MediaCodec 4006 and AudioTrack errors only`() {
        assertTrue(com.maxrave.data.mediaservice.isSingleShotHardwareRecoveryError(4006))
        assertTrue(com.maxrave.data.mediaservice.isSingleShotHardwareRecoveryError(4001))
        assertTrue(com.maxrave.data.mediaservice.isSingleShotHardwareRecoveryError(4003))
        assertTrue(com.maxrave.data.mediaservice.isSingleShotHardwareRecoveryError(5001))
        assertTrue(com.maxrave.data.mediaservice.isSingleShotHardwareRecoveryError(5002))

        assertFalse(com.maxrave.data.mediaservice.isSingleShotHardwareRecoveryError(4002))
        assertFalse(com.maxrave.data.mediaservice.isSingleShotHardwareRecoveryError(4004))
        assertFalse(com.maxrave.data.mediaservice.isSingleShotHardwareRecoveryError(4005))
        assertFalse(com.maxrave.data.mediaservice.isSingleShotHardwareRecoveryError(2001))
    }
}
