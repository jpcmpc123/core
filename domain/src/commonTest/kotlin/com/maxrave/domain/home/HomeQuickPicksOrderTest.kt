package com.maxrave.domain.home

import com.maxrave.domain.data.model.home.Content
import com.maxrave.domain.data.model.home.HomeItem
import com.maxrave.domain.data.model.home.isQuickPicksShelf
import com.maxrave.domain.data.model.home.isQuickPicksStrapline
import com.maxrave.domain.data.model.home.isQuickPicksTitle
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
    fun recognizesQuickPicksByStraplineAndNeverMatchesSongMixesOrShorts() {
        val byStrapline =
            HomeItem(
                contents = listOf(songContent("v1")),
                title = "New localized name",
                subtitle = "START RADIO FROM A SONG",
            )
        assertTrue(isQuickPicksStrapline("INICIE UM RÁDIO A PARTIR DE UMA MÚSICA"))
        assertTrue(byStrapline.isQuickPicksShelf())

        // Exact shape of YouTube's "Song mixes" from v1.0.63 log: 4 rows per column, Play all, no More.
        val songMixes =
            HomeItem(
                contents = List(20) { idx -> songContent("sm$idx") },
                title = "Song mixes",
                itemsPerColumn = 4,
                moreEndpoint = null,
                playAllEndpoint = YouTubeWatchEndpoint(videoId = "sm0", playlistId = "RDAMVMsm0"),
            )
        assertFalse(songMixes.isQuickPicksShelf())

        val shortsShelf =
            HomeItem(
                contents = listOf(songContent("s1")),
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
    fun normalizeQuickPicksShelvesDeduplicatesAnyDuplicateOrSyntheticQuickPicks() {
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

        val merged =
            mergeHomeShelvesWithQuickPicks(
                existing = listOf(synthetic, songMixes),
                incoming = listOf(nativeFirst, nativeDuplicate),
            )

        assertEquals(listOf("Quick picks", "Song mixes"), merged.map { it.title })
        assertEquals(1, merged.count { it.isQuickPicksShelf() })
        assertFalse(merged.first().isSyntheticQuickPicks)
        assertEquals("nat1", merged.first().contents.first()?.videoId)

        val directNormalized = listOf(songMixes, nativeFirst, nativeDuplicate).normalizeQuickPicksShelves()
        assertEquals(listOf("Quick picks", "Song mixes"), directNormalized.map { it.title })
        assertEquals(1, directNormalized.count { it.isQuickPicksShelf() })
    }
}
