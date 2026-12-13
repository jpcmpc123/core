package com.maxrave.data.repository

import com.maxrave.kotlinytmusicscraper.models.Artist
import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.WatchEndpoint
import com.maxrave.kotlinytmusicscraper.pages.NextResult
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SongRepositoryRelatedTest {
    private fun song(
        id: String,
        musicVideoType: String? = "MUSIC_VIDEO_TYPE_ATV",
        explicit: Boolean = false,
    ) = SongItem(
        id = id,
        title = "Title $id",
        artists = listOf(Artist(name = "Artist", id = "UC_1")),
        thumbnail = "https://img/$id.jpg",
        explicit = explicit,
        musicVideoType = musicVideoType,
    )

    private fun nextResult(
        endpoint: WatchEndpoint,
        items: List<SongItem>,
        continuation: String? = "CONT_NEXT",
    ) = NextResult(
        title = "Radio",
        items = items,
        continuation = continuation,
        endpoint = endpoint,
    )

    @Test
    fun `uses 1-RTT direct RDAMVM endpoint when candidates are returned`() =
        runBlocking {
            val seedId = "seed_123"
            val calls = mutableListOf<WatchEndpoint>()

            val result =
                fetchRelatedTracksWithFallback(
                    videoId = seedId,
                    radioAudioOnly = false,
                    watchVideoInsteadOfPlayingAudio = false,
                    explicitContentEnabled = true,
                ) { endpoint ->
                    calls.add(endpoint)
                    Result.success(
                        nextResult(
                            endpoint = endpoint,
                            items = listOf(song(seedId), song("rec_1"), song("rec_2")),
                            continuation = "CONT_1_RTT",
                        ),
                    )
                }

            assertTrue(result.isSuccess)
            assertEquals(1, calls.size)
            assertEquals(WatchEndpoint(videoId = seedId, playlistId = "RDAMVM$seedId"), calls.single())
            val (tracks, continuation) = result.getOrThrow()
            assertEquals(listOf("rec_1", "rec_2"), tracks.map { it.videoIdOrId() })
            assertEquals("CONT_1_RTT", continuation)
        }

    @Test
    fun `falls back to bare videoId endpoint when direct RDAMVM fails`() =
        runBlocking {
            val seedId = "ugc_456"
            val calls = mutableListOf<WatchEndpoint>()

            val result =
                fetchRelatedTracksWithFallback(
                    videoId = seedId,
                    radioAudioOnly = false,
                    watchVideoInsteadOfPlayingAudio = false,
                    explicitContentEnabled = true,
                ) { endpoint ->
                    calls.add(endpoint)
                    if (endpoint.playlistId != null) {
                        Result.failure(IllegalStateException("RDAMVM unavailable"))
                    } else {
                        Result.success(
                            nextResult(
                                endpoint = endpoint,
                                items = listOf(song(seedId), song("fallback_1")),
                                continuation = "CONT_FALLBACK",
                            ),
                        )
                    }
                }

            assertTrue(result.isSuccess)
            assertEquals(2, calls.size)
            assertEquals(WatchEndpoint(videoId = seedId, playlistId = "RDAMVM$seedId"), calls[0])
            assertEquals(WatchEndpoint(videoId = seedId), calls[1])
            val (tracks, continuation) = result.getOrThrow()
            assertEquals(listOf("fallback_1"), tracks.map { it.videoIdOrId() })
            assertEquals("CONT_FALLBACK", continuation)
        }

    @Test
    fun `falls back to bare videoId endpoint when direct RDAMVM returns empty or seed-only list`() =
        runBlocking {
            val seedId = "seed_empty"
            val calls = mutableListOf<WatchEndpoint>()

            val result =
                fetchRelatedTracksWithFallback(
                    videoId = seedId,
                    radioAudioOnly = false,
                    watchVideoInsteadOfPlayingAudio = false,
                    explicitContentEnabled = true,
                ) { endpoint ->
                    calls.add(endpoint)
                    if (endpoint.playlistId != null) {
                        Result.success(
                            nextResult(
                                endpoint = endpoint,
                                items = listOf(song(seedId)),
                                continuation = null,
                            ),
                        )
                    } else {
                        Result.success(
                            nextResult(
                                endpoint = endpoint,
                                items = listOf(song(seedId), song("automix_1"), song("automix_2")),
                                continuation = "CONT_AUTOMIX",
                            ),
                        )
                    }
                }

            assertTrue(result.isSuccess)
            assertEquals(2, calls.size)
            val (tracks, continuation) = result.getOrThrow()
            assertEquals(listOf("automix_1", "automix_2"), tracks.map { it.videoIdOrId() })
            assertEquals("CONT_AUTOMIX", continuation)
        }

    @Test
    fun `does not trigger fallback when 1-RTT direct page is 100 percent explicit and explicit is disabled`() =
        runBlocking {
            val seedId = "clean_seed"
            val calls = mutableListOf<WatchEndpoint>()

            val result =
                fetchRelatedTracksWithFallback(
                    videoId = seedId,
                    radioAudioOnly = false,
                    watchVideoInsteadOfPlayingAudio = false,
                    explicitContentEnabled = false,
                ) { endpoint ->
                    calls.add(endpoint)
                    Result.success(
                        nextResult(
                            endpoint = endpoint,
                            items = listOf(song(seedId), song("exp_1", explicit = true), song("exp_2", explicit = true)),
                            continuation = "CONT_NEXT_PAGE",
                        ),
                    )
                }

            assertTrue(result.isSuccess)
            assertEquals(1, calls.size)
            val (tracks, continuation) = result.getOrThrow()
            assertTrue(tracks.isEmpty())
            assertEquals("CONT_NEXT_PAGE", continuation)
        }

    @Test
    fun `returns failure when both direct and fallback calls fail`() =
        runBlocking {
            val seedId = "broken_id"
            val calls = mutableListOf<WatchEndpoint>()

            val result =
                fetchRelatedTracksWithFallback(
                    videoId = seedId,
                    radioAudioOnly = false,
                    watchVideoInsteadOfPlayingAudio = false,
                    explicitContentEnabled = true,
                ) { endpoint ->
                    calls.add(endpoint)
                    Result.failure(RuntimeException("network error for ${endpoint.playlistId ?: "fallback"}"))
                }

            assertTrue(result.isFailure)
            assertEquals(2, calls.size)
        }

    private fun SongItem.videoIdOrId(): String = id
}
