package com.maxrave.domain.utils

import com.maxrave.domain.data.entities.DownloadState
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint.WatchEndpointMusicSupportedConfigs.WatchEndpointMusicConfig.Companion.MUSIC_VIDEO_TYPE_ATV
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint.WatchEndpointMusicSupportedConfigs.WatchEndpointMusicConfig.Companion.MUSIC_VIDEO_TYPE_OMV
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OfflineCollectionMergeHelperTest {
    private fun song(
        videoId: String,
        title: String = "Track $videoId",
        artists: List<String> = listOf("Artist A"),
        durationSec: Int = 200,
        videoType: String = MUSIC_VIDEO_TYPE_ATV,
        downloadState: Int = DownloadState.STATE_NOT_DOWNLOADED,
        albumId: String? = "MPREb_1",
    ) = SongEntity(
        videoId = videoId,
        albumId = albumId,
        albumName = "Album One",
        artistId = listOf("UC1"),
        artistName = artists,
        duration = "3:20",
        durationSeconds = durationSec,
        isAvailable = true,
        isExplicit = false,
        likeStatus = "INDIFFERENT",
        thumbnails = "https://img/$videoId.jpg",
        title = title,
        videoType = videoType,
        category = null,
        resultType = null,
        downloadState = downloadState,
    )

    @Test
    fun mergeOfflineAlbumTracksAppendsIndividuallyDownloadedSongAndPreservesOrder() {
        val entitySongs = listOf(song("id1", "First"), song("id2", "Second"))
        val albumIdSongs =
            listOf(
                song("id2", "Second", downloadState = DownloadState.STATE_DOWNLOADED),
                song("id3", "Third", downloadState = DownloadState.STATE_DOWNLOADED),
            )

        val merged = mergeOfflineAlbumTracks(entitySongs, albumIdSongs)

        assertEquals(listOf("id1", "id2", "id3"), merged.map { it.videoId })
        assertEquals(DownloadState.STATE_DOWNLOADED, merged[1].downloadState)
        assertEquals(DownloadState.STATE_DOWNLOADED, merged[2].downloadState)
    }

    @Test
    fun mergeOfflineAlbumTracksDeduplicatesOmvAndPrefersDownloadedAtv() {
        val omv =
            song(
                videoId = "omv_1",
                title = "My Song (Official Music Video)",
                videoType = MUSIC_VIDEO_TYPE_OMV,
                durationSec = 205,
                downloadState = DownloadState.STATE_NOT_DOWNLOADED,
            )
        val atvDownloaded =
            song(
                videoId = "atv_1",
                title = "My Song",
                videoType = MUSIC_VIDEO_TYPE_ATV,
                durationSec = 200,
                downloadState = DownloadState.STATE_DOWNLOADED,
            )

        assertTrue(isLikelyOmvAtvDuplicate(omv, atvDownloaded))

        val merged = mergeOfflineAlbumTracks(listOf(omv), listOf(atvDownloaded))
        assertEquals(listOf("atv_1"), merged.map { it.videoId })
        assertEquals(DownloadState.STATE_DOWNLOADED, merged.first().downloadState)
    }

    @Test
    fun isLikelyOmvAtvDuplicateRejectsDifferentDurationOrArtist() {
        val base = song("v1", title = "Intro", artists = listOf("Artist A"), durationSec = 120)
        val differentArtist = song("v2", title = "Intro", artists = listOf("Artist B"), durationSec = 120)
        val differentDuration = song("v3", title = "Intro", artists = listOf("Artist A"), durationSec = 240)

        assertFalse(isLikelyOmvAtvDuplicate(base, differentArtist))
        assertFalse(isLikelyOmvAtvDuplicate(base, differentDuration))
    }

    @Test
    fun mergePlaylistTrackIdsReplacesOmvWithAtvInPlaceAndHandlesPartialExisting() {
        val omv =
            song(
                videoId = "omv_1",
                title = "Song One (Official Video)",
                videoType = MUSIC_VIDEO_TYPE_OMV,
                durationSec = 182,
            )
        val atv =
            song(
                videoId = "atv_1",
                title = "Song One",
                videoType = MUSIC_VIDEO_TYPE_ATV,
                durationSec = 180,
                downloadState = DownloadState.STATE_DOWNLOADED,
            )
        val other = song("vid_2", title = "Song Two")

        val replaced =
            mergePlaylistTrackIds(
                existingTrackIds = listOf("omv_1", "vid_2"),
                existingSongsById = mapOf("omv_1" to omv, "vid_2" to other),
                incomingSong = atv,
            )
        assertEquals(listOf("atv_1", "vid_2"), replaced)

        val fromEmpty =
            mergePlaylistTrackIds(
                existingTrackIds = emptyList(),
                existingSongsById = emptyMap(),
                incomingSong = other,
                fallbackTrackIds = listOf("omv_1"),
            )
        assertEquals(listOf("omv_1", "vid_2"), fromEmpty)
    }

    @Test
    fun mergePlaylistTracksPreservingTailKeepsTailOnlyWhenContinuationRemains() {
        val fresh = listOf("a", "b")
        val existing = listOf("b", "c", "d")

        assertEquals(listOf("a", "b", "c", "d"), mergePlaylistTracksPreservingTail(fresh, existing, hasMoreContinuation = true))
        assertEquals(listOf("a", "b"), mergePlaylistTracksPreservingTail(fresh, existing, hasMoreContinuation = false))
    }
}
