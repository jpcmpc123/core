package com.maxrave.data.repository

import com.maxrave.common.LOCAL_DEVICE_AUDIO_PREFIX
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.model.home.Content
import com.maxrave.domain.data.model.home.HomeItem
import com.maxrave.domain.data.model.home.isQuickPicksShelf
import com.maxrave.domain.data.model.searchResult.songs.Artist
import com.maxrave.domain.data.model.searchResult.songs.Thumbnail
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HomeQuickPicksFallbackTest {
    private fun song(
        id: String,
        title: String = "Track $id",
        isLive: Boolean = false,
    ) = Content(
        album = null,
        artists = listOf(Artist(id = "art_$id", name = "Artist $id")),
        description = null,
        isExplicit = false,
        playlistId = null,
        browseId = null,
        thumbnails = listOf(Thumbnail(544, "https://example.com/$id.jpg", 544)),
        title = title,
        videoId = id,
        views = null,
        isLive = isLive,
    )

    private fun playlistShelf(title: String = "Song mixes") =
        HomeItem(
            contents =
                listOf(
                    Content(
                        album = null,
                        artists = emptyList(),
                        description = "Mix",
                        isExplicit = false,
                        playlistId = "RDAMPL123",
                        browseId = "VLRDAMPL123",
                        thumbnails = emptyList(),
                        title = "Replay Mix",
                        videoId = null,
                        views = null,
                    ),
                ),
            title = title,
        )

    private fun songEntity(
        id: String,
        title: String = "Local $id",
    ) = SongEntity(
        videoId = id,
        albumId = null,
        albumName = null,
        artistId = listOf("a_$id"),
        artistName = listOf("Artist $id"),
        duration = "180",
        durationSeconds = 180,
        isAvailable = true,
        isExplicit = false,
        likeStatus = "LIKE",
        thumbnails = "https://example.com/$id.jpg",
        title = title,
        videoType = "MUSIC_VIDEO_TYPE_ATV",
        category = null,
        resultType = null,
        liked = true,
    )

    @Test
    fun `fallback A uses live radio from home song seed and rotates seeds across refreshes`() =
        runBlocking {
            val listenAgain = HomeItem(contents = listOf(song("s1"), song("s2"), song("s3")), title = "Listen again")
            val requestedSeeds = mutableListOf<String>()

            val first =
                resolveFallbackQuickPicks(
                    shelves = listOf(listenAgain),
                    seedRotationIndex = 0,
                    fetchRadio = { seed ->
                        requestedSeeds.add(seed)
                        listOf(song("r1"), song("r2"), song("r3"), song("r4"))
                    },
                    loadCached = { emptyList() },
                    loadLocalFallback = { emptyList() },
                )
            val second =
                resolveFallbackQuickPicks(
                    shelves = listOf(listenAgain),
                    seedRotationIndex = 1,
                    fetchRadio = { seed ->
                        requestedSeeds.add(seed)
                        listOf(song("r5"), song("r6"), song("r7"), song("r8"))
                    },
                    loadCached = { emptyList() },
                    loadLocalFallback = { emptyList() },
                )

            assertEquals(listOf("s1", "s2"), requestedSeeds)
            assertEquals("radio_fallback:4", first.sourceTag)
            val firstShelf = assertNotNull(first.shelf)
            assertTrue(firstShelf.isQuickPicksShelf())
            assertTrue(firstShelf.isSyntheticQuickPicks)
            assertEquals("RDAMVMs1", firstShelf.playAllEndpoint?.playlistId)

            val secondShelf = assertNotNull(second.shelf)
            assertEquals("RDAMVMs2", secondShelf.playAllEndpoint?.playlistId)
        }

    @Test
    fun `fallback B promotes home songs when radio returns empty`() =
        runBlocking {
            val listenAgain =
                HomeItem(
                    contents = listOf(song("h1"), song("h2"), song("h3"), song("h4"), song("h5")),
                    title = "Listen again",
                )

            val result =
                resolveFallbackQuickPicks(
                    shelves = listOf(playlistShelf(), listenAgain),
                    seedRotationIndex = 0,
                    fetchRadio = { emptyList() },
                    loadCached = { listOf(song("c1"), song("c2"), song("c3"), song("c4")) },
                    loadLocalFallback = { emptyList() },
                )

            assertEquals("home_songs_fallback:5", result.sourceTag)
            val shelf = assertNotNull(result.shelf)
            assertEquals(listOf("h1", "h2", "h3", "h4", "h5"), shelf.contents.mapNotNull { it?.videoId })
        }

    @Test
    fun `fallback C restores cached quick picks isolated by account and TTL`() =
        runBlocking {
            val nativeShelf =
                HomeItem(
                    contents = listOf(song("c1"), song("c2"), song("c3"), song("c4")),
                    title = "Quick picks",
                )
            val now = 1_750_000_000_000L
            val accA = computeHomeAccountKey("SAPISID=accountA")
            val accB = computeHomeAccountKey("SAPISID=accountB")
            val encoded = assertNotNull(encodeQuickPicksSnapshot(nativeShelf, accA, now))

            // Account isolation & TTL
            assertEquals(4, decodeQuickPicksSnapshot(encoded, accA, now + 10_000L).size)
            assertTrue(decodeQuickPicksSnapshot(encoded, accB, now + 10_000L).isEmpty())
            assertTrue(decodeQuickPicksSnapshot(encoded, accA, now + QUICK_PICKS_CACHE_TTL_MILLIS + 1L).isEmpty())

            val result =
                resolveFallbackQuickPicks(
                    shelves = listOf(playlistShelf()),
                    seedRotationIndex = 0,
                    fetchRadio = { emptyList() },
                    loadCached = { decodeQuickPicksSnapshot(encoded, accA, now + 10_000L) },
                    loadLocalFallback = { emptyList() },
                )

            assertEquals("cached_fallback:4", result.sourceTag)
            assertEquals(listOf("c1", "c2", "c3", "c4"), result.shelf?.contents?.mapNotNull { it?.videoId })
        }

    @Test
    fun `fallback D uses Room local history and filters out local device audio ids`() =
        runBlocking {
            val localEntities =
                listOf(
                    songEntity("${LOCAL_DEVICE_AUDIO_PREFIX}1001", title = "Local MP3"),
                    songEntity("yt1"),
                    songEntity("yt2"),
                    songEntity("yt3"),
                    songEntity("yt4"),
                )
            val localSongs = collectLocalFallbackSongs(recent = localEntities, mostPlayed = emptyList(), liked = emptyList())
            assertEquals(listOf("yt1", "yt2", "yt3", "yt4"), localSongs.mapNotNull { it.videoId })

            val result =
                resolveFallbackQuickPicks(
                    shelves = listOf(playlistShelf()),
                    seedRotationIndex = 0,
                    fetchRadio = { emptyList() },
                    loadCached = { emptyList() },
                    loadLocalFallback = { localSongs },
                )

            assertEquals("local_fallback:4", result.sourceTag)
            assertEquals(listOf("yt1", "yt2", "yt3", "yt4"), result.shelf?.contents?.mapNotNull { it?.videoId })
        }

    @Test
    fun `finalizeHomeShelvesWithQuickPicks drops empty native shelf and puts fallback first`() {
        val emptyNative = HomeItem(contents = emptyList(), title = "Quick picks")
        val fallback = buildSyntheticQuickPicksShelf(listOf(song("f1"), song("f2"), song("f3"), song("f4")), seedVideoId = "f1")
        val other = playlistShelf()

        val finalized = finalizeHomeShelvesWithQuickPicks(listOf(other, emptyNative), fallbackShelf = fallback)
        assertEquals(2, finalized.size)
        assertTrue(finalized[0].isSyntheticQuickPicks)
        assertFalse(finalized[1].isQuickPicksShelf())
        assertEquals("Song mixes", finalized[1].title)
    }

    @Test
    fun `finalizeHomeShelvesWithQuickPicks preserves Song mixes and never duplicates native Quick picks`() {
        val songMixes =
            HomeItem(
                contents = listOf(song("sm1"), song("sm2"), song("sm3"), song("sm4")),
                title = "Song mixes",
                itemsPerColumn = 4,
            )
        val nativeQuickPicks1 =
            HomeItem(
                contents = listOf(song("qp1"), song("qp2"), song("qp3"), song("qp4")),
                title = "Quick picks",
                subtitle = "Start radio from a song",
            )
        val nativeQuickPicks2 =
            HomeItem(
                contents = listOf(song("qp5"), song("qp6")),
                title = "Quick picks",
                subtitle = "Start radio from a song",
            )

        val finalized = finalizeHomeShelvesWithQuickPicks(listOf(songMixes, nativeQuickPicks1, nativeQuickPicks2), fallbackShelf = null)
        assertEquals(listOf("Quick picks", "Song mixes"), finalized.map { it.title })
        assertEquals(1, finalized.count { it.isQuickPicksShelf() })
        assertEquals("qp1", finalized[0].contents.first()?.videoId)
    }
}
