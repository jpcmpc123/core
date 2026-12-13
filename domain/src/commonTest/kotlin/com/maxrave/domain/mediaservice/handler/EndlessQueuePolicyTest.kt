package com.maxrave.domain.mediaservice.handler

import com.maxrave.common.LOCAL_DEVICE_PLAYLIST_ID
import com.maxrave.common.localDeviceAudioId
import com.maxrave.domain.data.model.browse.album.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EndlessQueuePolicyTest {
    private fun track(
        videoId: String = "song_1",
        category: String? = null,
        resultType: String? = null,
        videoType: String? = "MUSIC_VIDEO_TYPE_ATV",
    ) = Track(
        album = null,
        artists = null,
        duration = null,
        durationSeconds = 180,
        isAvailable = true,
        isExplicit = false,
        likeStatus = null,
        thumbnails = null,
        title = "Title $videoId",
        videoId = videoId,
        videoType = videoType,
        category = category,
        feedbackTokens = null,
        resultType = resultType,
    )

    @Test
    fun `allows endless queue on online dynamic lists with null playlistId`() {
        val data =
            QueueData.Data(
                listTracks = listOf(track("fav_1")),
                playlistId = null,
                playlistType = PlaylistType.RADIO,
                allowEndlessQueue = true,
            )
        assertTrue(EndlessQueuePolicy.canExtendQueue(data, data.listTracks.last(), isOnline = true))
    }

    @Test
    fun `allows endless queue on playlist suggestions and artist popular tracks`() {
        val data =
            QueueData.Data(
                listTracks = listOf(track("pop_1")),
                playlistId = null,
                playlistType = PlaylistType.PLAYLIST,
                allowEndlessQueue = true,
            )
        assertTrue(EndlessQueuePolicy.canExtendQueue(data, data.listTracks.last(), isOnline = true))
    }

    @Test
    fun `blocks endless queue when offline`() {
        val data =
            QueueData.Data(
                listTracks = listOf(track("fav_1")),
                playlistId = null,
                playlistType = PlaylistType.RADIO,
                allowEndlessQueue = true,
            )
        assertFalse(EndlessQueuePolicy.canExtendQueue(data, data.listTracks.last(), isOnline = false))
    }

    @Test
    fun `blocks endless queue when allowEndlessQueue is false even online`() {
        val downloaded =
            QueueData.Data(
                listTracks = listOf(track("dl_1")),
                playlistId = null,
                playlistType = PlaylistType.RADIO,
                allowEndlessQueue = false,
            )
        assertFalse(EndlessQueuePolicy.canExtendQueue(downloaded, downloaded.listTracks.last(), isOnline = true))
    }

    @Test
    fun `blocks endless queue for On-Device queues and local device track ids`() {
        val deviceQueue =
            QueueData.Data(
                listTracks = listOf(track("abc")),
                playlistId = LOCAL_DEVICE_PLAYLIST_ID,
                playlistType = PlaylistType.LOCAL_PLAYLIST,
            )
        assertFalse(EndlessQueuePolicy.canExtendQueue(deviceQueue, deviceQueue.listTracks.last(), isOnline = true))

        val deviceSearchQueue =
            QueueData.Data(
                listTracks = listOf(track("abc")),
                playlistId = LOCAL_DEVICE_AUDIO_SEARCH_PLAYLIST_ID,
                playlistType = PlaylistType.LOCAL_PLAYLIST,
            )
        assertFalse(EndlessQueuePolicy.canExtendQueue(deviceSearchQueue, deviceSearchQueue.listTracks.last(), isOnline = true))

        val localIdTrack = track(localDeviceAudioId(42L))
        val unlabelledQueue =
            QueueData.Data(
                listTracks = listOf(localIdTrack),
                playlistId = null,
                playlistType = PlaylistType.LOCAL_PLAYLIST,
            )
        assertFalse(EndlessQueuePolicy.canExtendQueue(unlabelledQueue, localIdTrack, isOnline = true))
    }

    @Test
    fun `blocks endless queue for podcasts across type id and track metadata`() {
        val byType =
            QueueData.Data(
                listTracks = listOf(track("ep_1")),
                playlistId = "PL_custom",
                playlistType = PlaylistType.PODCAST,
            )
        assertTrue(EndlessQueuePolicy.isPodcastQueue(byType, byType.listTracks.last()))
        assertFalse(EndlessQueuePolicy.canExtendQueue(byType, byType.listTracks.last(), isOnline = true))

        val byMpsp =
            QueueData.Data(
                listTracks = listOf(track("ep_2")),
                playlistId = "VLMPSP12345",
                playlistType = PlaylistType.PLAYLIST,
            )
        assertFalse(EndlessQueuePolicy.canExtendQueue(byMpsp, byMpsp.listTracks.last(), isOnline = true))

        val byTrackCategory = track("ep_3", category = "Podcast", resultType = "Podcast", videoType = null)
        val byEpisodeMeta =
            QueueData.Data(
                listTracks = listOf(byTrackCategory),
                playlistId = null,
                playlistType = PlaylistType.PLAYLIST,
            )
        assertFalse(EndlessQueuePolicy.canExtendQueue(byEpisodeMeta, byTrackCategory, isOnline = true))

        val byVideoType = track("ep_4", videoType = "MUSIC_VIDEO_TYPE_PODCAST_EPISODE")
        val byVideoTypeData =
            QueueData.Data(
                listTracks = listOf(byVideoType),
                playlistId = null,
                playlistType = PlaylistType.PLAYLIST,
            )
        assertFalse(EndlessQueuePolicy.canExtendQueue(byVideoTypeData, byVideoType, isOnline = true))
    }

    @Test
    fun `blocks endless queue if already seeded from RDAMVM of lastTrack`() {
        val last = track("seed_99")
        val data =
            QueueData.Data(
                listTracks = listOf(last),
                playlistId = "RDAMVMseed_99",
                playlistType = PlaylistType.RADIO,
            )
        assertFalse(EndlessQueuePolicy.canExtendQueue(data, last, isOnline = true))
    }

    @Test
    fun `blocks endless queue when lastTrack is null`() {
        val data = QueueData.Data(listTracks = emptyList(), playlistId = null)
        assertFalse(EndlessQueuePolicy.canExtendQueue(data, null, isOnline = true))
    }

    @Test
    fun `addToQueueBlock respects allowEndlessQueue false`() {
        val downloaded =
            QueueData(
                data =
                    QueueData.Data(
                        listTracks = listOf(track("dl_1")),
                        playlistId = null,
                        playlistType = PlaylistType.RADIO,
                        allowEndlessQueue = false,
                    ),
            )
        assertNull(downloaded.addToQueueBlock(endlessQueue = true))

        val favorites =
            QueueData(
                data =
                    QueueData.Data(
                        listTracks = listOf(track("fav_1")),
                        playlistId = null,
                        playlistType = PlaylistType.RADIO,
                        allowEndlessQueue = true,
                    ),
            )
        assertEquals(AddToQueueBlock.ENDLESS_QUEUE, favorites.addToQueueBlock(endlessQueue = true))
    }
}
