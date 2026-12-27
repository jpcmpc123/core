package com.maxrave.data.repository

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SongInfoHealthGuardTest {
    @Test
    fun negativeSongInfoCacheBlocksRepeatedTimeoutsForSameTrackWhileAllowingOthers() {
        val guard = SongInfoHealthGuard(circuitTtlMs = 30_000L, negativeCacheTtlMs = 900_000L)
        guard.recordFailure(
            videoId = "CsRO0Yqe7Ic",
            isOfflineOrDns = false,
            isTransient = true,
            recordedOfficialDns = false,
            nowMs = 1_000L,
        )
        // Single timeout caches the failing track negatively without tripping the global circuit.
        assertFalse(guard.isCircuitOpen(1_000L))
        assertTrue(guard.isTrackNegativelyCached("CsRO0Yqe7Ic", 10_000L))
        assertFalse(guard.isTrackNegativelyCached("AMyvgyv0340", 10_000L))
        // Expires after 15 minutes.
        assertFalse(guard.isTrackNegativelyCached("CsRO0Yqe7Ic", 901_000L))
    }

    @Test
    fun twoConsecutiveTimeoutsOpenGlobalCircuitAndNetworkSwitchClearsAllState() {
        val guard = SongInfoHealthGuard(circuitTtlMs = 30_000L, negativeCacheTtlMs = 900_000L)
        guard.recordFailure("trackA", isOfflineOrDns = false, isTransient = true, recordedOfficialDns = false, nowMs = 1_000L)
        guard.recordFailure("trackB", isOfflineOrDns = false, isTransient = true, recordedOfficialDns = false, nowMs = 2_000L)
        assertTrue(guard.isCircuitOpen(15_000L))
        assertTrue(guard.isTrackNegativelyCached("trackA", 15_000L))
        assertTrue(guard.isTrackNegativelyCached("trackB", 15_000L))

        // On network restore/switch, both global circuit and negative entries clear so normal tracks
        // that timed out during a silent outage are never stuck for 15 minutes.
        guard.onNetworkRestoredOrSwitched()
        assertFalse(guard.isCircuitOpen(15_000L))
        assertFalse(guard.isTrackNegativelyCached("trackA", 15_000L))
        assertFalse(guard.isTrackNegativelyCached("trackB", 15_000L))
    }

    @Test
    fun offlineDnsErrorOpensGlobalCircuitWithoutPoisoningPerTrackNegativeCache() {
        val guard = SongInfoHealthGuard(circuitTtlMs = 30_000L, negativeCacheTtlMs = 900_000L)
        guard.recordFailure(
            videoId = "normalTrack",
            isOfflineOrDns = true,
            isTransient = true,
            recordedOfficialDns = true,
            nowMs = 5_000L,
        )
        assertTrue(guard.isCircuitOpen(10_000L))
        assertFalse(guard.isTrackNegativelyCached("normalTrack", 10_000L))
        assertFalse(guard.isCircuitOpen(35_000L))
    }
}
