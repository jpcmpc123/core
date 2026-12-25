package com.maxrave.media3.service.download

import androidx.media3.exoplayer.offline.Download
import com.maxrave.domain.data.entities.DownloadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadStateCombineTest {
    @Test
    fun completedAudioWithoutVideoIsDownloaded() {
        assertEquals(
            DownloadState.STATE_DOWNLOADED,
            combineDownloadStates(Download.STATE_COMPLETED, null),
        )
    }

    @Test
    fun completedAudioAndVideoIsDownloaded() {
        assertEquals(
            DownloadState.STATE_DOWNLOADED,
            combineDownloadStates(Download.STATE_COMPLETED, Download.STATE_COMPLETED),
        )
    }

    @Test
    fun failedAudioOrVideoNeverStuckInDownloading() {
        assertEquals(
            DownloadState.STATE_NOT_DOWNLOADED,
            combineDownloadStates(Download.STATE_FAILED, null),
        )
        assertEquals(
            DownloadState.STATE_NOT_DOWNLOADED,
            combineDownloadStates(null, Download.STATE_FAILED),
        )
        assertEquals(
            DownloadState.STATE_NOT_DOWNLOADED,
            combineDownloadStates(Download.STATE_COMPLETED, Download.STATE_FAILED),
        )
        assertEquals(
            DownloadState.STATE_NOT_DOWNLOADED,
            combineDownloadStates(Download.STATE_FAILED, Download.STATE_COMPLETED),
        )
    }

    @Test
    fun removingOverridesAnyStateToNotDownloaded() {
        assertEquals(
            DownloadState.STATE_NOT_DOWNLOADED,
            combineDownloadStates(Download.STATE_REMOVING, Download.STATE_COMPLETED),
        )
        assertEquals(
            DownloadState.STATE_NOT_DOWNLOADED,
            combineDownloadStates(Download.STATE_COMPLETED, Download.STATE_REMOVING),
        )
    }

    @Test
    fun queuedAndStoppedWaitingForRequirementsMapToPreparing() {
        assertEquals(
            DownloadState.STATE_PREPARING,
            combineDownloadStates(Download.STATE_QUEUED, null),
        )
        assertEquals(
            DownloadState.STATE_PREPARING,
            combineDownloadStates(Download.STATE_STOPPED, null),
        )
        assertEquals(
            DownloadState.STATE_PREPARING,
            combineDownloadStates(Download.STATE_STOPPED, Download.STATE_STOPPED),
        )
    }

    @Test
    fun downloadingAndRestartingMapToDownloading() {
        assertEquals(
            DownloadState.STATE_DOWNLOADING,
            combineDownloadStates(Download.STATE_DOWNLOADING, null),
        )
        assertEquals(
            DownloadState.STATE_DOWNLOADING,
            combineDownloadStates(Download.STATE_RESTARTING, null),
        )
        assertEquals(
            DownloadState.STATE_DOWNLOADING,
            combineDownloadStates(null, Download.STATE_COMPLETED),
        )
    }

    @Test
    fun parseDurationSecondsSupportsMmSsAndHhMmSs() {
        assertEquals(42_254, parseDurationSeconds("704:14"))
        assertEquals(42_254, parseDurationSeconds("11:44:14"))
        assertEquals(225, parseDurationSeconds("3:45"))
        assertNull(parseDurationSeconds("invalid"))
        assertNull(parseDurationSeconds(""))
        assertNull(parseDurationSeconds(null))
    }

    @Test
    fun startupCleanupRemovesStoppedAndOversizedIncompleteButPreservesCompleted() {
        assertTrue(shouldCleanupIncompleteDownloadOnStartup(Download.STATE_STOPPED, 180))
        assertTrue(shouldCleanupIncompleteDownloadOnStartup(Download.STATE_QUEUED, 42_255))
        assertTrue(shouldCleanupIncompleteDownloadOnStartup(Download.STATE_DOWNLOADING, 42_255))
        assertFalse(shouldCleanupIncompleteDownloadOnStartup(Download.STATE_DOWNLOADING, 3_600))
        assertFalse(shouldCleanupIncompleteDownloadOnStartup(Download.STATE_DOWNLOADING, null))
        assertFalse(shouldCleanupIncompleteDownloadOnStartup(Download.STATE_COMPLETED, 42_255))
    }

    @Test
    fun stallTrackerTriggersAfterThreeStalledCyclesAndResetsOnProgress() {
        val tracker = DownloadStallTracker(maxStallCycles = 3)
        assertFalse(tracker.recordProgress("ta2fO9EeoJ0", 1_000L))
        assertFalse(tracker.recordProgress("ta2fO9EeoJ0", 1_000L))
        assertFalse(tracker.recordProgress("ta2fO9EeoJ0", 1_000L))
        assertTrue(tracker.recordProgress("ta2fO9EeoJ0", 1_000L))

        assertFalse(tracker.recordProgress("ta2fO9EeoJ0", 2_000L))
        assertFalse(tracker.recordProgress("ta2fO9EeoJ0", 2_000L))
        tracker.clear("ta2fO9EeoJ0")
        assertFalse(tracker.recordProgress("ta2fO9EeoJ0", 2_000L))
    }
}
