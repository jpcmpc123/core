package com.maxrave.common

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NetworkCoordinatorTest {
    @BeforeTest
    fun setUp() {
        NetworkCoordinator.resetForTest()
    }

    @AfterTest
    fun tearDown() {
        NetworkCoordinator.resetForTest()
    }

    @Test
    fun onNetworkChangedEvictsPoolsAndNotifiesListeners() {
        var evictCount = 0
        var listenerCalls = 0
        var lastOnline = false
        var lastSwitched = false

        NetworkCoordinator.registerEvictHandler { evictCount++ }
        NetworkCoordinator.registerNetworkListener { online, switched ->
            listenerCalls++
            lastOnline = online
            lastSwitched = switched
        }

        NetworkCoordinator.recordTransportFailure(1_000L)
        assertTrue(NetworkCoordinator.isRecentTransportFailure(nowMs = 5_000L))

        NetworkCoordinator.onNetworkChanged(online = true, switched = true, evictPools = true)

        assertTrue(NetworkCoordinator.isOnline)
        assertEquals(1, evictCount)
        assertEquals(1, listenerCalls)
        assertTrue(lastOnline)
        assertTrue(lastSwitched)
        assertFalse(NetworkCoordinator.isRecentTransportFailure(nowMs = 5_000L))
    }

    @Test
    fun transportFailureWindowExpiresAfter15Seconds() {
        NetworkCoordinator.recordTransportFailure(10_000L)
        assertTrue(NetworkCoordinator.isRecentTransportFailure(nowMs = 24_999L))
        assertFalse(NetworkCoordinator.isRecentTransportFailure(nowMs = 25_000L))
        assertFalse(NetworkCoordinator.isRecentTransportFailure(nowMs = 9_999L))

        NetworkCoordinator.clearTransportFailure()
        assertFalse(NetworkCoordinator.isRecentTransportFailure(nowMs = 12_000L))
        assertNull(NetworkCoordinator.activeMediaId)
    }

    @Test
    fun offlineDnsErrorRecordedOnlyForOfficialYouTubeHosts() {
        val thirdParty = RuntimeException("Unable to resolve host \"api.pipepipe.dev\": No address associated with hostname")
        assertFalse(NetworkCoordinator.recordOfflineOrDnsError(nowMs = 10_000L, error = thirdParty, knownOfficialYouTubeHost = true))
        assertFalse(NetworkCoordinator.isRecentOfflineOrDnsError(nowMs = 11_000L))

        val appleMusic = RuntimeException("Unable to resolve host \"amp-api-edge.music.apple.com\"")
        assertFalse(NetworkCoordinator.recordOfflineOrDnsError(nowMs = 10_000L, error = appleMusic, knownOfficialYouTubeHost = false))
        assertFalse(NetworkCoordinator.isRecentOfflineOrDnsError(nowMs = 11_000L))

        val officialYt = RuntimeException("Unable to resolve host \"music.youtube.com\": No address associated with hostname")
        assertTrue(NetworkCoordinator.recordOfflineOrDnsError(nowMs = 10_000L, error = officialYt, knownOfficialYouTubeHost = false))
        assertTrue(NetworkCoordinator.isRecentOfflineOrDnsError(nowMs = 24_999L))
        assertFalse(NetworkCoordinator.isRecentOfflineOrDnsError(nowMs = 25_000L))

        NetworkCoordinator.onNetworkChanged(online = true, switched = false, evictPools = false)
        assertFalse(NetworkCoordinator.isRecentOfflineOrDnsError(nowMs = 12_000L))
    }
}
