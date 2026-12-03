package com.maxrave.data.repository

import com.maxrave.common.LOCAL_DEVICE_AUDIO_PREFIX
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.model.home.Content
import com.maxrave.domain.data.model.home.HomeItem
import com.maxrave.domain.data.model.home.isQuickPicksShelf
import com.maxrave.domain.data.model.searchResult.songs.Artist
import com.maxrave.domain.data.model.searchResult.songs.Thumbnail
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint.WatchEndpointMusicSupportedConfigs.WatchEndpointMusicConfig.Companion.MUSIC_VIDEO_TYPE_ATV
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint.WatchEndpointMusicSupportedConfigs.WatchEndpointMusicConfig.Companion.MUSIC_VIDEO_TYPE_OMV
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint.WatchEndpointMusicSupportedConfigs.WatchEndpointMusicConfig.Companion.MUSIC_VIDEO_TYPE_UGC
import com.maxrave.kotlinytmusicscraper.models.Artist as ScraperArtist
import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.Thumbnail as ScraperThumbnail
import com.maxrave.kotlinytmusicscraper.models.Thumbnails as ScraperThumbnails
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HomeQuickPicksFallbackTest {
    private fun song(
        id: String,
        artistName: String = "Artist $id",
        title: String = "Track $id",
        isLive: Boolean = false,
        videoType: String? = MUSIC_VIDEO_TYPE_ATV,
        views: String? = null,
        thumbnails: List<Thumbnail> = listOf(Thumbnail(544, "https://lh3.googleusercontent.com/$id=w544-h544", 544)),
    ) = Content(
        album = null,
        artists = listOf(Artist(id = "art_$artistName", name = artistName)),
        description = null,
        isExplicit = false,
        playlistId = null,
        browseId = null,
        thumbnails = thumbnails,
        title = title,
        videoId = id,
        views = views,
        videoType = videoType,
        isLive = isLive,
    )

    private fun scraperSong(
        id: String,
        title: String = "Track $id",
        artist: String = "Artist $id",
        musicVideoType: String? = MUSIC_VIDEO_TYPE_ATV,
        counterpart: SongItem? = null,
        width: Int = 544,
        height: Int = 544,
        thumbUrl: String = "https://lh3.googleusercontent.com/$id=w$width-h$height",
    ) = SongItem(
        id = id,
        title = title,
        artists = listOf(ScraperArtist(name = artist, id = "art_$artist")),
        duration = 180,
        thumbnail = thumbUrl,
        thumbnails = ScraperThumbnails(listOf(ScraperThumbnail(url = thumbUrl, width = width, height = height))),
        musicVideoType = musicVideoType,
        counterpart = counterpart,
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
        videoType: String = MUSIC_VIDEO_TYPE_ATV,
        thumbnail: String = "https://lh3.googleusercontent.com/$id=w544-h544",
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
        thumbnails = thumbnail,
        title = title,
        videoType = videoType,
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
                            song("vid_omv", artistName = "Video Channel", videoType = MUSIC_VIDEO_TYPE_OMV),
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
    fun `fallback E uses Room local history and filters out local device audio ids and video entities`() =
        runBlocking {
            val localEntities =
                listOf(
                    songEntity("${LOCAL_DEVICE_AUDIO_PREFIX}1001", title = "Local MP3"),
                    songEntity("omv_local", title = "Teto - Paypal", videoType = MUSIC_VIDEO_TYPE_OMV),
                    songEntity("ugc_local", title = "Fan Video", videoType = MUSIC_VIDEO_TYPE_UGC),
                    songEntity("ytimg_legacy", title = "Legacy Video", videoType = "", thumbnail = "https://i.ytimg.com/vi/abc/hqdefault.jpg"),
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
    fun `normalizeQuickPicksQueueItems swaps OMV for audio counterpart and drops videos without audio counterpart`() {
        val paypalAudio = scraperSong(id = "paypal_atv", title = "Paypal", artist = "Teto", musicVideoType = MUSIC_VIDEO_TYPE_ATV)
        val paypalVideo =
            scraperSong(
                id = "ti0i3AWqOYQ",
                title = "Teto - Paypal",
                artist = "30PRAUM",
                musicVideoType = MUSIC_VIDEO_TYPE_OMV,
                counterpart = paypalAudio,
                width = 1280,
                height = 720,
                thumbUrl = "https://i.ytimg.com/vi/ti0i3AWqOYQ/maxresdefault.jpg",
            )
        val ugcOnly =
            scraperSong(
                id = "ugc_only",
                title = "Live Clip (Official Video)",
                artist = "Channel X",
                musicVideoType = MUSIC_VIDEO_TYPE_UGC,
                counterpart = null,
                width = 1280,
                height = 720,
            )
        val omvWithoutCounterpart =
            scraperSong(
                id = "omv_only",
                title = "Music Video Only",
                artist = "Channel Y",
                musicVideoType = MUSIC_VIDEO_TYPE_OMV,
                counterpart = null,
            )
        val untyped16x9 =
            scraperSong(
                id = "untyped_16_9",
                title = "Untyped Video",
                artist = "Channel Z",
                musicVideoType = null,
                width = 400,
                height = 225,
                thumbUrl = "https://i.ytimg.com/vi/untyped_16_9/hqdefault.jpg",
            )
        val pureAudio = scraperSong(id = "atv_1", title = "Pedro Pedreiro", artist = "Quarteto Em Cy", musicVideoType = MUSIC_VIDEO_TYPE_ATV)

        val normalized =
            normalizeQuickPicksQueueItems(
                items = listOf(pureAudio, paypalVideo, ugcOnly, omvWithoutCounterpart, untyped16x9),
                limit = 20,
            )

        assertEquals(listOf("atv_1", "paypal_atv"), normalized.mapNotNull { it.videoId })
        assertEquals("Paypal", normalized[1].title)
        assertEquals("Teto", normalized[1].artists?.firstOrNull()?.name)
        assertEquals(MUSIC_VIDEO_TYPE_ATV, normalized[1].videoType)
    }

    @Test
    fun `video shelves like Music videos for you and video items never enter Quick picks or radio seeds`() =
        runBlocking {
            val musicVideosShelf =
                HomeItem(
                    contents =
                        listOf(
                            song("mv1", artistName = "30PRAUM", title = "Teto - Paypal", videoType = MUSIC_VIDEO_TYPE_OMV),
                            song(
                                "mv2",
                                artistName = "Channel",
                                title = "Clip 16:9",
                                videoType = null,
                                thumbnails = listOf(Thumbnail(180, "https://i.ytimg.com/vi/mv2/hqdefault.jpg", 320)),
                            ),
                            song("mv3", artistName = "Channel 2", title = "Video in Video Shelf", videoType = null),
                        ),
                    title = "Music videos for you",
                )
            val dailyDiscoverWithMixedVideo =
                HomeItem(
                    contents =
                        listOf(
                            song("s1", artistName = "Artist 1"),
                            song("s2", artistName = "Artist 2"),
                            song("s3", artistName = "Artist 3"),
                            song("s4", artistName = "Artist 4"),
                            song("vid_in_dd", artistName = "30PRAUM", title = "Teto - Paypal", videoType = MUSIC_VIDEO_TYPE_UGC),
                            song("vid_views", artistName = "Channel V", title = "Official Video", videoType = null, views = "12M views"),
                        ),
                    title = "Your daily discover",
                )

            val result =
                resolveFallbackQuickPicks(
                    shelves = listOf(musicVideosShelf, dailyDiscoverWithMixedVideo),
                    seedRotationIndex = 0,
                    fetchSupermix = { emptyList() },
                    fetchRadio = { emptyList() },
                    loadCached = { emptyList() },
                    loadLocalFallback = { emptyList() },
                )

            assertEquals("home_blend:4", result.sourceTag)
            val ids = assertNotNull(result.shelf).contents.mapNotNull { it?.videoId }
            assertEquals(setOf("s1", "s2", "s3", "s4"), ids.toSet())
            assertFalse("mv1" in ids)
            assertFalse("mv2" in ids)
            assertFalse("mv3" in ids)
            assertFalse("vid_in_dd" in ids)
            assertFalse("vid_views" in ids)
        }

    @Test
    fun `sanitizeNativeQuickPicksShelf strips videos and falls back if too few audio tracks remain`() {
        val mixedNative =
            HomeItem(
                contents =
                    listOf(
                        song("omv1", videoType = MUSIC_VIDEO_TYPE_OMV),
                        song("a1"),
                        song("a2"),
                        song("ugc1", videoType = MUSIC_VIDEO_TYPE_UGC),
                        song("a3"),
                        song("a4"),
                    ),
                title = "Quick picks",
                subtitle = "Start radio from a song",
                playAllEndpoint = YouTubeWatchEndpoint(videoId = "omv1", playlistId = "RDAMVMomv1"),
            )
        val sanitized = assertNotNull(sanitizeNativeQuickPicksShelf(mixedNative))
        assertEquals(listOf("a1", "a2", "a3", "a4"), sanitized.contents.mapNotNull { it?.videoId })
        assertEquals("a1", sanitized.playAllEndpoint?.videoId)

        val videoOnlyNative =
            HomeItem(
                contents =
                    listOf(
                        song("omv1", videoType = MUSIC_VIDEO_TYPE_OMV),
                        song("ugc1", videoType = MUSIC_VIDEO_TYPE_UGC),
                        song("a1"),
                    ),
                title = "Quick picks",
                subtitle = "Start radio from a song",
            )
        assertNull(sanitizeNativeQuickPicksShelf(videoOnlyNative))

        val fallback = buildSyntheticQuickPicksShelf(listOf(song("f1"), song("f2"), song("f3"), song("f4")), seedVideoId = "f1")
        val finalized = finalizeHomeShelvesWithQuickPicks(listOf(videoOnlyNative, playlistShelf()), fallbackShelf = fallback)
        assertEquals(2, finalized.size)
        assertTrue(finalized[0].isSyntheticQuickPicks)
        assertEquals(listOf("f1", "f2", "f3", "f4"), finalized[0].contents.mapNotNull { it?.videoId })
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
    fun `finalizeHomeShelvesWithQuickPicks never duplicates native Quick picks and preserves unrelated shelves`() {
        val playlistMixes = playlistShelf(title = "Mixes de playlists")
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

        val finalized = finalizeHomeShelvesWithQuickPicks(listOf(playlistMixes, nativeQuickPicks1, nativeQuickPicks2), fallbackShelf = null)
        assertEquals(listOf("Quick picks", "Mixes de playlists"), finalized.map { it.title })
        assertEquals(1, finalized.count { it.isQuickPicksShelf() })
        assertEquals("qp1", finalized[0].contents.first()?.videoId)
    }

    @Test
    fun `pt-BR home shelves exclude generic Brazilian editorial shelves and deprioritize Ouvir de novo`() =
        runBlocking {
            val ouvirDeNovo =
                HomeItem(
                    contents = listOf(song("odn1", artistName = "ODN 1"), song("odn2", artistName = "ODN 2")),
                    title = "Ouvir de novo",
                )
            val favoritosAntigos =
                HomeItem(
                    contents = listOf(song("fa1", artistName = "FavAnt 1"), song("fa2", artistName = "FavAnt 2")),
                    title = "Favoritos antigos",
                )
            val descobertas =
                HomeItem(
                    contents = listOf(song("dd1", artistName = "Desc 1"), song("dd2", artistName = "Desc 2")),
                    title = "Suas descobertas diárias",
                )
            val hitsAtemporais = HomeItem(contents = listOf(song("ha1", artistName = "Hits 1")), title = "Hits atemporais")
            val coversRemixes = HomeItem(contents = listOf(song("cr1", artistName = "Cover 1")), title = "Covers e remixes")
            val emAlta = HomeItem(contents = listOf(song("tr1", artistName = "Trending 1")), title = "Músicas em alta para você")
            val especialSamba = HomeItem(contents = listOf(song("es1", artistName = "Samba 1")), title = "Especial Samba e Pagode")

            val result =
                resolveFallbackQuickPicks(
                    shelves =
                        listOf(
                            hitsAtemporais,
                            coversRemixes,
                            emAlta,
                            especialSamba,
                            ouvirDeNovo,
                            favoritosAntigos,
                            descobertas,
                        ),
                    seedRotationIndex = 0,
                    fetchSupermix = { emptyList() },
                    fetchRadio = { emptyList() },
                    loadCached = { emptyList() },
                    loadLocalFallback = { emptyList() },
                )

            val ids = assertNotNull(result.shelf).contents.mapNotNull { it?.videoId }
            assertEquals(listOf("dd1", "fa1", "dd2", "fa2", "odn1", "odn2"), ids)
            assertFalse("ha1" in ids)
            assertFalse("cr1" in ids)
            assertFalse("tr1" in ids)
            assertFalse("es1" in ids)

            val ptBrNative =
                HomeItem(
                    contents = listOf(song("p1"), song("p2"), song("p3"), song("p4")),
                    title = "Destaques",
                    subtitle = "Inicie uma rádio com uma música",
                )
            assertTrue(ptBrNative.isQuickPicksShelf())
        }

    @Test
    fun `Mixes de músicas and Song mixes are promoted to Quick picks in exact YTM order without videos or duplication`() {
        val otherTopShelf = HomeItem(contents = listOf(song("oa1")), title = "Ouvir de novo")
        val mixesDeMusicas =
            HomeItem(
                contents =
                    listOf(
                        song("ytm1", artistName = "Elis Regina", title = "Vento De Maio"),
                        song("omv_drop", artistName = "Video Channel", title = "Clip OMV", videoType = MUSIC_VIDEO_TYPE_OMV),
                        song("ytm2", artistName = "City High", title = "What Would You Do?"),
                        song("ugc_drop", artistName = "Fan Channel", title = "Clip UGC", videoType = MUSIC_VIDEO_TYPE_UGC),
                        song("ytm3", artistName = "vehlxx e RAINCOATISCOOL", title = "Devil In The Flesh"),
                        song("ytm4", artistName = "iluminim", title = "E se eu te dissesse tudo?"),
                    ),
                title = "Mixes de músicas",
                itemsPerColumn = 4,
                playAllEndpoint = YouTubeWatchEndpoint(videoId = "ytm1", playlistId = "RDAMVMytm1"),
            )
        val afterShelf = HomeItem(contents = listOf(song("af1")), title = "Suas descobertas diárias")

        val selection = assertNotNull(findWinningNativeQuickPicks(listOf(otherTopShelf, mixesDeMusicas, afterShelf)))
        assertEquals("native_song_mixes:4(droppedVideos=2)", selection.sourceTag)
        assertEquals(listOf("ytm1", "ytm2", "ytm3", "ytm4"), selection.sanitizedShelf.contents.mapNotNull { it?.videoId })

        val finalized = finalizeHomeShelvesWithQuickPicks(listOf(otherTopShelf, mixesDeMusicas, afterShelf), fallbackShelf = null)
        assertEquals(listOf("Mixes de músicas", "Ouvir de novo", "Suas descobertas diárias"), finalized.map { it.title })
        assertEquals(1, finalized.count { it.isQuickPicksShelf() })
        assertEquals(listOf("ytm1", "ytm2", "ytm3", "ytm4"), finalized[0].contents.mapNotNull { it?.videoId })
        assertEquals("ytm1", finalized[0].playAllEndpoint?.videoId)
    }

    @Test
    fun `classic Quick picks wins over Song mixes without duplication and playlist-only Song mixes stays untouched`() {
        val classicQp =
            HomeItem(
                contents = listOf(song("c1"), song("c2"), song("c3"), song("c4")),
                title = "Quick picks",
                subtitle = "Start radio from a song",
            )
        val songMixes =
            HomeItem(
                contents = listOf(song("sm1"), song("sm2"), song("sm3"), song("sm4")),
                title = "Song mixes",
                itemsPerColumn = 4,
            )

        val selection = assertNotNull(findWinningNativeQuickPicks(listOf(songMixes, classicQp)))
        assertEquals("native_classic:4", selection.sourceTag)

        val finalized = finalizeHomeShelvesWithQuickPicks(listOf(songMixes, classicQp), fallbackShelf = null)
        assertEquals(listOf("Quick picks"), finalized.map { it.title })
        assertEquals(1, finalized.count { it.isQuickPicksShelf() })

        val playlistCardSongMixes = playlistShelf(title = "Song mixes")
        assertFalse(playlistCardSongMixes.isQuickPicksShelf())
        assertNull(findWinningNativeQuickPicks(listOf(playlistCardSongMixes)))
        val withFallback =
            finalizeHomeShelvesWithQuickPicks(
                listOf(playlistCardSongMixes),
                fallbackShelf = buildSyntheticQuickPicksShelf(listOf(song("f1"), song("f2"), song("f3"), song("f4")), seedVideoId = "f1"),
            )
        assertEquals(listOf("Quick picks", "Song mixes"), withFallback.map { it.title })
    }

    @Test
    fun `Mixes de músicas with fewer than 4 audio tracks after filtering falls back cleanly`() {
        val videoHeavySongMixes =
            HomeItem(
                contents =
                    listOf(
                        song("a1"),
                        song("omv1", videoType = MUSIC_VIDEO_TYPE_OMV),
                        song("omv2", videoType = MUSIC_VIDEO_TYPE_OMV),
                        song("ugc1", videoType = MUSIC_VIDEO_TYPE_UGC),
                    ),
                title = "Mixes de músicas",
                itemsPerColumn = 4,
            )
        assertNull(findWinningNativeQuickPicks(listOf(videoHeavySongMixes)))

        val fallback = buildSyntheticQuickPicksShelf(listOf(song("f1"), song("f2"), song("f3"), song("f4")), seedVideoId = "f1")
        val finalized = finalizeHomeShelvesWithQuickPicks(listOf(videoHeavySongMixes, playlistShelf("Mixes da biblioteca")), fallbackShelf = fallback)
        assertEquals(2, finalized.size)
        assertTrue(finalized[0].isSyntheticQuickPicks)
        assertEquals(listOf("f1", "f2", "f3", "f4"), finalized[0].contents.mapNotNull { it?.videoId })
    }
}
