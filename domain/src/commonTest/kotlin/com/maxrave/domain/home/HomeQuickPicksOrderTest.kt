package com.maxrave.domain.home

import com.maxrave.domain.data.model.home.Content
import com.maxrave.domain.data.model.home.HomeItem
import com.maxrave.domain.data.model.home.isClassicQuickPicksShelf
import com.maxrave.domain.data.model.home.isDailyDiscoverShelf
import com.maxrave.domain.data.model.home.isDailyDiscoverTitle
import com.maxrave.domain.data.model.home.isQuickPicksShelf
import com.maxrave.domain.data.model.home.isQuickPicksStrapline
import com.maxrave.domain.data.model.home.isQuickPicksTitle
import com.maxrave.domain.data.model.home.isSongMixesQuickPicksShelf
import com.maxrave.domain.data.model.home.mergeHomeShelvesWithQuickPicks
import com.maxrave.domain.data.model.home.normalizeQuickPicksShelves
import com.maxrave.domain.data.model.home.prioritizeQuickPicksFirst
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HomeQuickPicksOrderTest {
    private fun songContent(
        videoId: String,
        title: String = "Track $videoId",
    ) = Content(
        album = null,
        artists = emptyList(),
        description = null,
        isExplicit = false,
        playlistId = null,
        browseId = null,
        thumbnails = emptyList(),
        title = title,
        videoId = videoId,
        views = null,
    )

    private fun playlistCard(
        playlistId: String = "RDAMPL123",
        title: String = "Replay Mix",
    ) = Content(
        album = null,
        artists = emptyList(),
        description = "Mix",
        isExplicit = false,
        playlistId = playlistId,
        browseId = "VL$playlistId",
        thumbnails = emptyList(),
        title = title,
        videoId = null,
        views = null,
    )

    @Test
    fun recognizesQuickPicksTitlesAcrossLocalizedYouTubeVariants() {
        assertTrue(isQuickPicksTitle("Quick picks"))
        assertTrue(isQuickPicksTitle("Escolhas rápidas"))
        assertTrue(isQuickPicksTitle("Escolha a dedo"))
        assertTrue(isQuickPicksTitle("Selecciones rápidas"))
        assertTrue(isQuickPicksTitle("Selección rápida"))
        assertTrue(isQuickPicksTitle("Sélection rapide"))
        assertTrue(isQuickPicksTitle("Custom Title", localizedQuickPicksTitle = "Custom Title"))
        assertFalse(isQuickPicksTitle("Ouvir novamente"))
        assertFalse(isQuickPicksTitle("Song mixes"))
        assertFalse(isQuickPicksTitle("Trending songs"))
    }

    @Test
    fun recognizesQuickPicksByStraplineAndSongMixesWhileRejectingShortsAndPlaylists() {
        val byStrapline =
            HomeItem(
                contents = listOf(songContent("v1")),
                title = "New localized name",
                subtitle = "START RADIO FROM A SONG",
            )
        assertTrue(isQuickPicksStrapline("INICIE UM RÁDIO A PARTIR DE UMA MÚSICA"))
        assertTrue(isQuickPicksStrapline("INICIE UMA RÁDIO COM UMA MÚSICA"))
        assertTrue(byStrapline.isClassicQuickPicksShelf())
        assertTrue(byStrapline.isQuickPicksShelf())

        // YouTube Music's renamed Quick picks ("Song mixes" / "Mixes de músicas") with playable songs.
        val songMixes =
            HomeItem(
                contents = List(20) { idx -> songContent("sm$idx") },
                title = "Song mixes",
                itemsPerColumn = 4,
                moreEndpoint = null,
                playAllEndpoint = YouTubeWatchEndpoint(videoId = "sm0", playlistId = "RDAMVMsm0"),
            )
        assertTrue(songMixes.isSongMixesQuickPicksShelf())
        assertTrue(songMixes.isQuickPicksShelf())

        val mixesDeMusicas =
            HomeItem(
                contents = List(4) { idx -> songContent("mm$idx") },
                title = "Mixes de músicas",
            )
        assertTrue(mixesDeMusicas.isSongMixesQuickPicksShelf())
        assertTrue(mixesDeMusicas.isQuickPicksShelf())

        // Playlist-only "Song mixes" must never match Quick picks.
        val playlistSongMixes =
            HomeItem(
                contents = listOf(playlistCard()),
                title = "Song mixes",
            )
        assertFalse(playlistSongMixes.isQuickPicksShelf())

        // "Heard in Shorts" has the same 4-row grid shape + Play all, so it must still be rejected.
        val shortsShelf =
            HomeItem(
                contents = listOf(songContent("s1"), songContent("s2"), songContent("s3"), songContent("s4")),
                title = "Heard in Shorts",
                itemsPerColumn = 4,
                moreEndpoint = null,
                playAllEndpoint = YouTubeWatchEndpoint(videoId = "s1", playlistId = "RDAMVMs1"),
            )
        assertFalse(shortsShelf.isQuickPicksShelf())
    }

    @Test
    fun rejectsEmptyQuickPicksShelfAndNonQuickPicksShelves() {
        val emptyQuickPicks = HomeItem(contents = emptyList(), title = "Quick picks")
        assertFalse(emptyQuickPicks.isQuickPicksShelf())

        val trending = HomeItem(contents = listOf(songContent("v1")), title = "Trending songs")
        assertFalse(trending.isQuickPicksShelf())
    }

    @Test
    fun movesQuickPicksToFirstIndexWhilePreservingRelativeOrderOfOtherShelves() {
        val listenAgain = HomeItem(contents = listOf(songContent("la1")), title = "Ouvir novamente")
        val recommended = HomeItem(contents = listOf(songContent("rec1")), title = "Álbuns recomendados")
        val quickPicks = HomeItem(contents = listOf(songContent("qp1")), title = "Escolha a dedo")
        val trending = HomeItem(contents = listOf(songContent("tr1")), title = "Em alta")

        val reordered = listOf(listenAgain, recommended, quickPicks, trending).prioritizeQuickPicksFirst("Escolhas rápidas")
        assertEquals(
            listOf("Escolha a dedo", "Ouvir novamente", "Álbuns recomendados", "Em alta"),
            reordered.map { it.title },
        )

        // Already first stays unchanged
        assertEquals(reordered, reordered.prioritizeQuickPicksFirst("Escolhas rápidas"))
    }

    @Test
    fun normalizeQuickPicksShelvesAppliesClassicThenSongMixesThenSyntheticAndDeduplicates() {
        val synthetic =
            HomeItem(
                contents = listOf(songContent("syn1")),
                title = "Quick picks",
                isSyntheticQuickPicks = true,
            )
        val songMixes =
            HomeItem(
                contents = listOf(songContent("sm1")),
                title = "Song mixes",
                itemsPerColumn = 4,
                playAllEndpoint = YouTubeWatchEndpoint(videoId = "sm1", playlistId = "RDAMVMsm1"),
            )
        val albumsShelf =
            HomeItem(
                contents = listOf(playlistCard(title = "Mixtape")),
                title = "Álbuns para você",
            )
        val nativeFirst =
            HomeItem(
                contents = listOf(songContent("nat1")),
                title = "Quick picks",
                subtitle = "Start radio from a song",
            )
        val nativeDuplicate =
            HomeItem(
                contents = listOf(songContent("nat2")),
                title = "Quick picks",
                subtitle = "Start radio from a song",
            )

        // When classic Quick picks arrives alongside Song mixes and synthetic, classic wins and no duplicate Quick picks remains.
        val merged =
            mergeHomeShelvesWithQuickPicks(
                existing = listOf(synthetic, songMixes, albumsShelf),
                incoming = listOf(nativeFirst, nativeDuplicate),
            )
        assertEquals(listOf("Quick picks", "Álbuns para você"), merged.map { it.title })
        assertEquals(1, merged.count { it.isQuickPicksShelf() })
        assertFalse(merged.first().isSyntheticQuickPicks)
        assertEquals("nat1", merged.first().contents.first()?.videoId)

        // Without classic Quick picks, Song mixes beats synthetic fallback cleanly.
        val songMixesVsSynthetic = listOf(synthetic, albumsShelf, songMixes).normalizeQuickPicksShelves()
        assertEquals(listOf("Song mixes", "Álbuns para você"), songMixesVsSynthetic.map { it.title })
        assertEquals(1, songMixesVsSynthetic.count { it.isQuickPicksShelf() })
        assertEquals("sm1", songMixesVsSynthetic.first().contents.first()?.videoId)
    }

    @Test
    fun dailyDiscoverRecognitionIsMultilingualNeverCollidesWithQuickPicksAndPreservesNativeOrder() {
        assertTrue(isDailyDiscoverTitle("Your daily discover"))
        assertTrue(isDailyDiscoverTitle("Suas descobertas diárias"))
        assertTrue(isDailyDiscoverTitle("Descoberta diária"))
        assertTrue(isDailyDiscoverTitle("Descubrimiento diario"))
        assertTrue(isDailyDiscoverTitle("Découvertes du jour"))
        assertTrue(isDailyDiscoverTitle("Tägliche Entdeckungen"))
        assertTrue(isDailyDiscoverTitle("Scoperte del giorno"))
        assertFalse(isDailyDiscoverTitle("Quick picks"))

        val emptyDiscover = HomeItem(contents = emptyList(), title = "Your daily discover")
        assertFalse(emptyDiscover.isDailyDiscoverShelf())

        val playlistOnlyDiscover = HomeItem(contents = listOf(playlistCard()), title = "Suas descobertas diárias")
        assertFalse(playlistOnlyDiscover.isDailyDiscoverShelf())

        val discoverEnWithRadioSubtitle =
            HomeItem(
                contents = listOf(songContent("dd1")),
                title = "Your daily discover",
                subtitle = "Start radio from a song",
            )
        val discoverPtWithRadioSubtitle =
            HomeItem(
                contents = listOf(songContent("dd2")),
                title = "Suas descobertas diárias",
                subtitle = "Inicie um rádio a partir de uma música",
            )
        assertTrue(discoverEnWithRadioSubtitle.isDailyDiscoverShelf())
        assertTrue(discoverPtWithRadioSubtitle.isDailyDiscoverShelf())
        assertFalse(discoverEnWithRadioSubtitle.isClassicQuickPicksShelf())
        assertFalse(discoverEnWithRadioSubtitle.isQuickPicksShelf())
        assertFalse(discoverPtWithRadioSubtitle.isClassicQuickPicksShelf())
        assertFalse(discoverPtWithRadioSubtitle.isQuickPicksShelf())

        val listenAgain = HomeItem(contents = listOf(songContent("la1")), title = "Ouvir novamente")
        val quickPicks = HomeItem(contents = listOf(songContent("qp1")), title = "Escolha a dedo")
        val albumsShelf = HomeItem(contents = listOf(playlistCard(title = "Mixtape")), title = "Álbuns para você")
        val ordered = listOf(listenAgain, albumsShelf, discoverPtWithRadioSubtitle, quickPicks).normalizeQuickPicksShelves()
        assertEquals(
            listOf("Escolha a dedo", "Ouvir novamente", "Álbuns para você", "Suas descobertas diárias"),
            ordered.map { it.title },
        )
    }
}
