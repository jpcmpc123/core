package com.maxrave.data.parser

import com.maxrave.domain.utils.toSongEntity
import com.maxrave.kotlinytmusicscraper.models.AlbumItem
import com.maxrave.kotlinytmusicscraper.models.Artist
import com.maxrave.kotlinytmusicscraper.models.MusicResponsiveListItemRenderer
import com.maxrave.kotlinytmusicscraper.models.MusicShelfRenderer
import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.response.BrowseResponse
import com.maxrave.kotlinytmusicscraper.pages.AlbumPage
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PlaylistParserUnavailableTest {
    private val json =
        Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }

    private fun playlistHeader(): BrowseResponse.Header.MusicDetailHeaderRenderer =
        json.decodeFromString(
            """
            {
              "title": { "runs": [ { "text": "Test Playlist" } ] },
              "subtitle": { "runs": [ { "text": "Playlist" } ] },
              "secondSubtitle": { "runs": [ { "text": "2 songs" } ] },
              "thumbnail": { "musicThumbnailRenderer": { "thumbnail": { "thumbnails": [] } } },
              "menu": { "menuRenderer": { "items": [] } }
            }
            """.trimIndent(),
        )

    private fun trackContent(
        videoId: String,
        title: String,
        displayPolicy: String? = null,
    ): MusicShelfRenderer.Content {
        val policyJson = displayPolicy?.let { """, "musicItemRendererDisplayPolicy": "$it"""" }.orEmpty()
        val renderer =
            json.decodeFromString<MusicResponsiveListItemRenderer>(
                """
                {
                  "flexColumns": [
                    {
                      "musicResponsiveListItemFlexColumnRenderer": {
                        "text": { "runs": [ { "text": "$title" } ] }
                      }
                    },
                    {
                      "musicResponsiveListItemFlexColumnRenderer": {
                        "text": { "runs": [ { "text": "Artist" } ] }
                      }
                    }
                  ],
                  "playlistItemData": { "videoId": "$videoId" }$policyJson
                }
                """.trimIndent(),
            )
        return MusicShelfRenderer.Content(
            musicResponsiveListItemRenderer = renderer,
            musicMultiRowListItemRenderer = null,
            continuationItemRenderer = null,
        )
    }

    @Test
    fun greyOutDisplayPolicyFlagsTrackAndSongEntityAsUnavailable() {
        val browse =
            parsePlaylistData(
                header = playlistHeader(),
                listContent =
                    listOf(
                        trackContent("grey1", "Removed Song", "MUSIC_ITEM_RENDERER_DISPLAY_POLICY_GREY_OUT"),
                        trackContent("ok1", "Playable Song", null),
                    ),
                playlistId = "PL_TEST",
                viewString = "0 views",
            )
        assertNotNull(browse)
        assertEquals(2, browse.tracks.size)

        val unavailableTrack = browse.tracks.first { it.videoId == "grey1" }
        assertTrue(unavailableTrack.isUnavailable)
        assertTrue(unavailableTrack.toSongEntity().isUnavailable)

        val normalTrack = browse.tracks.first { it.videoId == "ok1" }
        assertFalse(normalTrack.isUnavailable)
        assertFalse(normalTrack.toSongEntity().isUnavailable)
        // Legacy isAvailable remains hardcoded false — UI/playback MUST rely on isUnavailable only
        assertFalse(normalTrack.isAvailable)
    }

    @Test
    fun albumParserPropagatesSongItemIsUnavailable() {
        val albumPage =
            AlbumPage(
                album =
                    AlbumItem(
                        browseId = "MPREb_test",
                        playlistId = "OLAK5uy_test",
                        title = "Test Album",
                        artists = listOf(Artist(name = "Artist", id = "UC1")),
                        year = 2025,
                        thumbnail = "https://example.com/thumb.jpg",
                    ),
                songs =
                    listOf(
                        SongItem(
                            id = "alb_bad",
                            title = "Unavailable Track",
                            artists = listOf(Artist(name = "Artist", id = "UC1")),
                            duration = 180,
                            thumbnail = "https://example.com/thumb.jpg",
                            isUnavailable = true,
                        ),
                        SongItem(
                            id = "alb_ok",
                            title = "Available Track",
                            artists = listOf(Artist(name = "Artist", id = "UC1")),
                            duration = 200,
                            thumbnail = "https://example.com/thumb.jpg",
                            isUnavailable = false,
                        ),
                    ),
                description = null,
                thumbnails = null,
                duration = "6:20",
                otherVersion = emptyList(),
            )

        val parsed = parseAlbumData(albumPage)
        assertTrue(parsed.tracks.first { it.videoId == "alb_bad" }.isUnavailable)
        assertFalse(parsed.tracks.first { it.videoId == "alb_ok" }.isUnavailable)
    }
}
