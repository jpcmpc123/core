package com.maxrave.domain.home

import com.maxrave.domain.data.model.home.Content
import com.maxrave.domain.data.model.home.HomeItem
import com.maxrave.domain.data.model.home.isQuickPicksShelf
import com.maxrave.domain.data.model.home.isQuickPicksStrapline
import com.maxrave.domain.data.model.home.isQuickPicksTitle
import com.maxrave.domain.data.model.home.mergeHomeShelvesWithQuickPicks
import com.maxrave.domain.data.model.home.prioritizeQuickPicksFirst
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HomeQuickPicksOrderTest {
    private fun songContent(videoId: String, title: String = "Track $videoId") =
        Content(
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
        assertFalse(isQuickPicksTitle("Trending songs"))
    }

    @Test
    fun recognizesQuickPicksByStraplineAndStructuralSignature() {
        val byStrapline =
            HomeItem(
                contents = listOf(songContent("v1")),
                title = "New localized name",
                subtitle = "START RADIO FROM A SONG",
            )
        assertTrue(isQuickPicksStrapline("INICIE UM RÁDIO A PARTIR DE UMA MÚSICA"))
        assertTrue(byStrapline.isQuickPicksShelf())

        val byStructure =
            HomeItem(
                contents = listOf(songContent("v1"), songContent("v2")),
                title = "Totally Unseen Title",
                itemsPerColumn = 4,
                moreEndpoint = null,
                playAllEndpoint = YouTubeWatchEndpoint(videoId = "v1", playlistId = "RDAMVMv1"),
            )
        assertTrue(byStructure.isQuickPicksShelf())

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
    fun mergeHomeShelvesWithQuickPicksReplacesSyntheticWhenNativeArrivesLater() {
        val synthetic =
            HomeItem(
                contents = listOf(songContent("syn1")),
                title = "Quick picks",
                isSyntheticQuickPicks = true,
            )
        val listenAgain = HomeItem(contents = listOf(songContent("la1")), title = "Listen again")
        val nativeQuickPicks =
            HomeItem(
                contents = listOf(songContent("nat1")),
                title = "Quick picks",
                subtitle = "Start radio from a song",
                isSyntheticQuickPicks = false,
            )
        val charts = HomeItem(contents = listOf(songContent("ch1")), title = "Charts")

        val merged =
            mergeHomeShelvesWithQuickPicks(
                existing = listOf(synthetic, listenAgain),
                incoming = listOf(charts, nativeQuickPicks),
            )

        assertEquals(listOf("Quick picks", "Listen again", "Charts"), merged.map { it.title })
        assertFalse(merged.first().isSyntheticQuickPicks)
        assertEquals("nat1", merged.first().contents.first()?.videoId)
    }
}
