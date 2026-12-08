package com.maxrave.media3.service.download

import androidx.media3.exoplayer.offline.Download
import com.maxrave.domain.data.entities.DownloadState
import org.junit.Assert.assertEquals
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
}
