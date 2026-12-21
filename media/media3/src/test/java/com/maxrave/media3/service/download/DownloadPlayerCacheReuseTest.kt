package com.maxrave.media3.service.download

import com.maxrave.common.ITAG
import com.maxrave.common.MERGING_DATA_TYPE
import com.maxrave.common.NetworkCoordinator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadPlayerCacheReuseTest {
    @After
    fun tearDown() {
        NetworkCoordinator.resetForTest()
    }

    @Test
    fun compatibleStoredItagOrHighQualityTwinPromotes() {
        assertTrue(
            isPlayerCacheCompatibleForDownload(
                storedItag = ITAG.AUDIO_OPUS_HIGH,
                requestedDownloadItag = ITAG.AUDIO_AAC_HIGH,
                streamQualityItag = ITAG.AUDIO_OPUS_MEDIUM,
                isVideo = false,
            ),
        )
        assertTrue(
            isPlayerCacheCompatibleForDownload(
                storedItag = ITAG.AUDIO_AAC_HIGH,
                requestedDownloadItag = ITAG.AUDIO_OPUS_HIGH,
                streamQualityItag = ITAG.AUDIO_OPUS_LOW,
                isVideo = false,
            ),
        )
    }

    @Test
    fun mismatchedStoredItagOrVideoTwinDoesNotPromote() {
        assertFalse(
            isPlayerCacheCompatibleForDownload(
                storedItag = ITAG.AUDIO_OPUS_LOW,
                requestedDownloadItag = ITAG.AUDIO_OPUS_HIGH,
                streamQualityItag = ITAG.AUDIO_OPUS_HIGH,
                isVideo = false,
            ),
        )
        assertFalse(
            isPlayerCacheCompatibleForDownload(
                storedItag = ITAG.AUDIO_OPUS_HIGH,
                requestedDownloadItag = ITAG.AUDIO_AAC_HIGH,
                streamQualityItag = ITAG.AUDIO_OPUS_HIGH,
                isVideo = true,
            ),
        )
    }

    @Test
    fun missingRoomFormatPromotesOnlyWhenDownloadQualityMatchesPlaybackQuality() {
        assertTrue(
            isPlayerCacheCompatibleForDownload(
                storedItag = null,
                requestedDownloadItag = ITAG.AUDIO_OPUS_MEDIUM,
                streamQualityItag = ITAG.AUDIO_OPUS_MEDIUM,
                isVideo = false,
            ),
        )
        assertFalse(
            isPlayerCacheCompatibleForDownload(
                storedItag = null,
                requestedDownloadItag = ITAG.AUDIO_OPUS_HIGH,
                streamQualityItag = ITAG.AUDIO_OPUS_MEDIUM,
                isVideo = false,
            ),
        )
    }

    @Test
    fun deferredEvictionsWaitUntilActiveMediaChanges() {
        val evicted = mutableListOf<String>()
        val deferred = DeferredPlayerCacheEvictions { id -> evicted += id }
        NetworkCoordinator.registerActiveMediaIdListener { _, next ->
            deferred.drain(next)
        }

        NetworkCoordinator.activeMediaId = "playing1"
        assertFalse(deferred.evictOrDefer("playing1", activeMediaId = "playing1"))
        assertFalse(deferred.evictOrDefer("${MERGING_DATA_TYPE.VIDEO}playing1", activeMediaId = "playing1"))
        assertTrue(evicted.isEmpty())
        assertEquals(setOf("playing1", "${MERGING_DATA_TYPE.VIDEO}playing1"), deferred.pendingIds())

        // Still active: drain must not evict
        assertEquals(0, deferred.drain("playing1"))
        assertTrue(evicted.isEmpty())

        // Switching track triggers eviction automatically via listener
        NetworkCoordinator.activeMediaId = "playing2"
        assertEquals(setOf("playing1", "${MERGING_DATA_TYPE.VIDEO}playing1"), evicted.toSet())
        assertTrue(deferred.pendingIds().isEmpty())
    }
}
