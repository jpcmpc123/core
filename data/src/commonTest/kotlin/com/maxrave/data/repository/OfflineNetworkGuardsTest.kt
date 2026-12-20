package com.maxrave.data.repository

import com.maxrave.common.NetworkCoordinator
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OfflineNetworkGuardsTest {
    @BeforeTest
    fun setUp() {
        NetworkCoordinator.resetForTest()
    }

    @AfterTest
    fun tearDown() {
        NetworkCoordinator.resetForTest()
    }

    @Test
    fun artistRetryAbortsWhenOfflineOrOnDnsError() {
        assertTrue(shouldAbortArtistRetry(isOnline = false, error = RuntimeException("any")))
        assertTrue(
            shouldAbortArtistRetry(
                isOnline = true,
                error = RuntimeException("Unable to resolve host \"music.youtube.com\": No address associated with hostname"),
            ),
        )
        assertFalse(shouldAbortArtistRetry(isOnline = true, error = RuntimeException("HTTP 500")))
    }

    @Test
    fun updateFormatCooldownConstantIsFiveMinutesAndTransportFailureWindowApplies() {
        assertEquals(5 * 60 * 1_000L, UPDATE_FORMAT_COOLDOWN_MS)
        NetworkCoordinator.recordTransportFailure(10_000L)
        assertTrue(NetworkCoordinator.isRecentTransportFailure(nowMs = 15_000L))
        assertFalse(NetworkCoordinator.isRecentTransportFailure(nowMs = 30_000L))
    }
}
