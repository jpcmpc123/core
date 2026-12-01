package com.maxrave.data.repository

import com.maxrave.common.LOCAL_DEVICE_AUDIO_PREFIX
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.model.home.Content
import com.maxrave.domain.data.model.home.HomeItem
import com.maxrave.domain.data.model.home.isQuickPicksShelf
import com.maxrave.domain.data.model.searchResult.songs.Artist
import com.maxrave.domain.data.model.searchResult.songs.Thumbnail
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint
import com.maxrave.domain.data.type.RecentlyType
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HomeQuickPicksFallbackTest {
    private fun song(
        id: String,
        artistName: String = "Artist $id",
        title: String = "Track $id",
        isLive: Boolean = false,
    ) = Content(
        album = null,
        artists = listOf(Artist(id = "art_$artistName", name = artistName)),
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

    private fun mixedForYouWithSupermix(supermixId: String = "RDTMAK5uy_supermix123") =
        HomeItem(
            contents =
                listOf(
                    Content(
                        album = null,
                        artists = emptyList(),
                        description = "Personalized mix",
                        isExplicit = false,
                        playlistId = supermixId,
                        browseId = "VL$supermixId",
                        thumbnails = emptyList(),
                        title = "My Supermix",
                        videoId = null,
                        views = null,
                        playEndpoint = YouTubeWatchEndpoint(playlistId = supermixId),
                    ),
                ),
            title = "Mixed for you",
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
    fun `fallback A uses My Supermix blended with personalized shelves and rotates on refresh`() =
        runBlocking {
            val dailyDiscover =
                HomeItem(
                    contents =
                        listOf(
                            song("dd1", artistName = "Indie Artist 1"),
                            song("dd2", artistName = "MPB Artist 1"),
                            song("dd3", artistName = "Rock Artist 1"),
                        ),
                    title = "Your daily discover",
                )
            val listenAgain =
                HomeItem(
                    contents =
                        listOf(
                            song("la1", artistName = "LA Artist 1"),
                            song("la2", artistName = "LA Artist 2"),
                        ),
                    title = "Listen again",
                )
            val supermixPool = (1..18).map { i -> song("sm$i", artistName = "Supermix Artist $i") }
            val requestedSupermixIds = mutableListOf<String>()

            val first =
                resolveFallbackQuickPicks(
                    shelves = listOf(listenAgain, mixedForYouWithSupermix(), dailyDiscover),
                    seedRotationIndex = 0,
                    fetchSupermix = { pid ->
                        requestedSupermixIds.add(pid)
                        supermixPool
                    },
                    fetchRadio = { emptyList() },
                    loadCached = { emptyList() },
                    loadLocalFallback = { emptyList() },
                )
            val second =
                resolveFallbackQuickPicks(
                    shelves = listOf(listenAgain, mixedForYouWithSupermix(), dailyDiscover),
                    seedRotationIndex = 1,
                    fetchSupermix = { pid ->
                        requestedSupermixIds.add(pid)
                        supermixPool
                    },
                    fetchRadio = { emptyList() },
                    loadCached = { emptyList() },
                    loadLocalFallback = { emptyList() },
                )

            assertEquals(listOf("RDTMAK5uy_supermix123", "RDTMAK5uy_supermix123"), requestedSupermixIds)
            assertEquals("supermix_blend:20", first.sourceTag)
            val firstShelf = assertNotNull(first.shelf)
            assertTrue(firstShelf.isQuickPicksShelf())
            assertTrue(firstShelf.isSyntheticQuickPicks)

            val firstIds = firstShelf.contents.mapNotNull { it?.videoId }
            assertEquals(20, firstIds.size)
            assertTrue(firstIds.any { it.startsWith("sm") })
            assertTrue(firstIds.any { it.startsWith("dd") })
            // Top Listen again covers are deprioritized while enough diverse songs exist
            assertFalse("la1" in firstIds)
            // Strict 1-song-per-artist diversity
            val firstArtists = firstShelf.contents.mapNotNull { it?.artists?.firstOrNull()?.name }
            assertEquals(firstArtists.size, firstArtists.toSet().size)

            val secondIds = assertNotNull(second.shelf).contents.mapNotNull { it?.videoId }
            assertFalse(firstIds == secondIds)
        }

    @Test
    fun `fallback B runs multi-seed parallel radio across distinct artists and interleaves styles`() =
        runBlocking {
            val dailyDiscover = HomeItem(contents = listOf(song("en1", artistName = "EnglishBand")), title = "Your daily discover")
            val forgotten = HomeItem(contents = listOf(song("pt1", artistName = "BandaBR")), title = "Forgotten favorites")
            val listenAgain = HomeItem(contents = listOf(song("jp1", artistName = "JPopArtist")), title = "Listen again")
            val genericShorts = HomeItem(contents = listOf(song("sh1", artistName = "ShortsViral")), title = "Heard in Shorts")
            val requestedSeeds = mutableListOf<String>()

            val result =
                resolveFallbackQuickPicks(
                    shelves = listOf(genericShorts, listenAgain, forgotten, dailyDiscover),
                    seedRotationIndex = 0,
                    fetchSupermix = { emptyList() },
                    fetchRadio = { seed ->
                        synchronized(requestedSeeds) { requestedSeeds.add(seed) }
                        when (seed) {
                            "en1" -> (1..6).map { i -> song("r_en_$i", artistName = "EN Radio $i") }
                            "pt1" -> (1..6).map { i -> song("r_pt_$i", artistName = "PT Radio $i") }
                            else -> (1..6).map { i -> song("r_jp_$i", artistName = "JP Radio $i") }
                        }
                    },
                    loadCached = { emptyList() },
                    loadLocalFallback = { emptyList() },
                )

            assertEquals(setOf("en1", "pt1", "jp1"), requestedSeeds.toSet())
            assertTrue(result.sourceTag.startsWith("multi_radio:"))
            val ids = assertNotNull(result.shelf).contents.mapNotNull { it?.videoId }
            assertTrue(ids.any { it.startsWith("r_en_") })
            assertTrue(ids.any { it.startsWith("r_pt_") })
            assertTrue(ids.any { it.startsWith("r_jp_") })
            assertFalse("sh1" in ids)
        }

    @Test
    fun `fallback C blends personalized home songs when supermix and radios return empty`() =
        runBlocking {
            val dailyDiscover =
                HomeItem(
                    contents = listOf(song("h1", artistName = "Artist A"), song("h2", artistName = "Artist B")),
                    title = "Your daily discover",
                )
            val forgotten =
                HomeItem(
                    contents = listOf(song("h3", artistName = "Artist C"), song("h4", artistName = "Artist D")),
                    title = "Forgotten favorites",
                )
            val genericEssentials =
                HomeItem(
                    contents = listOf(song("g1", artistName = "Generic 1"), song("g2", artistName = "Generic 2")),
                    title = "All-time essentials Brazil",
                )

            val result =
                resolveFallbackQuickPicks(
                    shelves = listOf(genericEssentials, forgotten, dailyDiscover),
                    seedRotationIndex = 0,
                    fetchSupermix = { emptyList() },
                    fetchRadio = { emptyList() },
                    loadCached = { listOf(song("c1"), song("c2"), song("c3"), song("c4")) },
                    loadLocalFallback = { emptyList() },
                )

            assertEquals("home_blend:4", result.sourceTag)
            val ids = assertNotNull(result.shelf).contents.mapNotNull { it?.videoId }
            assertEquals(setOf("h1", "h2", "h3", "h4"), ids.toSet())
        }

    @Test
    fun `fallback D restores cached quick picks isolated by account and TTL`() =
        runBlocking {
            val nativeShelf =
                HomeItem(
                    contents =
                        listOf(
                            song("c1", artistName = "Cache A"),
                            song("c2", artistName = "Cache B"),
                            song("c3", artistName = "Cache C"),
                            song("c4", artistName = "Cache D"),
                        ),
                    title = "Quick picks",
                )
            val now = 1_750_000_000_000L
            val accA = computeHomeAccountKey("SAPISID=accountA")
            val accB = computeHomeAccountKey("SAPISID=accountB")
            val encoded = assertNotNull(encodeQuickPicksSnapshot(nativeShelf, accA, now))

            assertEquals(4, decodeQuickPicksSnapshot(encoded, accA, now + 10_000L).size)
            assertTrue(decodeQuickPicksSnapshot(encoded, accB, now + 10_000L).isEmpty())
            assertTrue(decodeQuickPicksSnapshot(encoded, accA, now + QUICK_PICKS_CACHE_TTL_MILLIS + 1L).isEmpty())

            val result =
                resolveFallbackQuickPicks(
                    shelves = listOf(playlistShelf()),
                    seedRotationIndex = 0,
                    fetchSupermix = { emptyList() },
                    fetchRadio = { emptyList() },
                    loadCached = { decodeQuickPicksSnapshot(encoded, accA, now + 10_000L) },
                    loadLocalFallback = { emptyList() },
                )

            assertEquals("cached_fallback:4", result.sourceTag)
            assertEquals(listOf("c1", "c2", "c3", "c4"), result.shelf?.contents?.mapNotNull { it?.videoId })
        }

    @Test
    fun `fallback E uses Room local history and filters out local device audio ids`() =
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
                    fetchSupermix = { emptyList() },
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
