package com.maxrave.domain.data.model.home

import com.maxrave.domain.data.model.searchResult.songs.Thumbnail
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint

data class HomeItem(
    val contents: List<Content?>,
    val title: String,
    val subtitle: String? = null,
    val thumbnail: List<Thumbnail>? = null,
    val channelId: String? = null,
    val moreEndpoint: MoreEndpoint? = null,
    /**
     * Rows YouTube stacks per column (`numItemsPerColumn`). It is set on song-list shelves only
     * (Quick picks, Heard in Shorts, Trending songs) and null on every card shelf.
     */
    val itemsPerColumn: Int? = null,
    /**
     * The header's "Play all" button, which YouTube sends in place of "More" on some shelves: a
     * watch endpoint with `videoId` + `params` and no `playlistId`. `/next` turns it into a finite
     * queue of the shelf's songs.
     */
    val playAllEndpoint: YouTubeWatchEndpoint? = null,
    val isSyntheticQuickPicks: Boolean = false,
) {
    /**
     * Where the section's "More" button leads on YouTube Music — a browse page, not a play action.
     * Null when the section ships no such button, which is common: the button is per section.
     *
     * [pageType] is YouTube's own statement of what the target is (`MUSIC_PAGE_TYPE_*`), so routing
     * follows it instead of guessing from the id. `FEmusic_*` pages carry none: they are generic
     * shelf pages.
     */
    data class MoreEndpoint(
        val browseId: String,
        val params: String? = null,
        val pageType: String? = null,
    ) {
        companion object {
            const val PAGE_TYPE_ALBUM = "MUSIC_PAGE_TYPE_ALBUM"
            const val PAGE_TYPE_AUDIOBOOK = "MUSIC_PAGE_TYPE_AUDIOBOOK"
            const val PAGE_TYPE_PLAYLIST = "MUSIC_PAGE_TYPE_PLAYLIST"
            const val PAGE_TYPE_ARTIST = "MUSIC_PAGE_TYPE_ARTIST"
            const val PAGE_TYPE_USER_CHANNEL = "MUSIC_PAGE_TYPE_USER_CHANNEL"
            const val PAGE_TYPE_PODCAST = "MUSIC_PAGE_TYPE_PODCAST_SHOW_DETAIL_PAGE"
        }
    }
}

fun HomeItem.hasPlayableSongs(): Boolean = contents.any { !it?.videoId.isNullOrBlank() }

fun isQuickPicksTitle(
    title: String,
    localizedQuickPicksTitle: String? = null,
): Boolean =
    (!localizedQuickPicksTitle.isNullOrBlank() && title.equals(localizedQuickPicksTitle, ignoreCase = true)) ||
        title.contains("quick pick", ignoreCase = true) ||
        title.contains("escolha", ignoreCase = true) ||
        title.contains("selecciones r", ignoreCase = true) ||
        title.contains("selección r", ignoreCase = true) ||
        title.contains("sélection r", ignoreCase = true) ||
        title.contains("schnellauswahl", ignoreCase = true) ||
        title.contains("scelte rapide", ignoreCase = true) ||
        title.contains("pilihan cepat", ignoreCase = true) ||
        title.contains("szybki wybór", ignoreCase = true) ||
        title.contains("hızlı seçim", ignoreCase = true) ||
        title.contains("snelle keuze", ignoreCase = true) ||
        title.contains("lựa chọn nhanh", ignoreCase = true) ||
        title.contains("クイック", ignoreCase = true) ||
        title.contains("빠른 선곡", ignoreCase = true) ||
        title.contains("быстр", ignoreCase = true) && title.contains("подбор", ignoreCase = true) ||
        title.contains("rychlý výběr", ignoreCase = true)

fun isQuickPicksStrapline(subtitle: String?): Boolean {
    val normalized = subtitle?.trim() ?: return false
    if (normalized.isEmpty()) return false
    return normalized.contains("start radio from a song", ignoreCase = true) ||
        normalized.contains("inicie um rádio", ignoreCase = true) ||
        normalized.contains("inicie uma rádio", ignoreCase = true) ||
        normalized.contains("comece um rádio", ignoreCase = true) ||
        normalized.contains("comece uma rádio", ignoreCase = true) ||
        normalized.contains("iniciar uma rádio", ignoreCase = true) ||
        normalized.contains("iniciar radio", ignoreCase = true) ||
        normalized.contains("empezar una radio", ignoreCase = true) ||
        normalized.contains("démarrer une radio", ignoreCase = true) ||
        normalized.contains("radio aus einem song", ignoreCase = true) ||
        normalized.contains("avvia radio", ignoreCase = true) ||
        normalized.contains("mulai radio", ignoreCase = true)
}

fun HomeItem.isQuickPicksShelf(localizedQuickPicksTitle: String? = null): Boolean {
    if (!hasPlayableSongs()) return false
    if (isSyntheticQuickPicks) return true
    if (isQuickPicksTitle(title, localizedQuickPicksTitle)) return true
    return isQuickPicksStrapline(subtitle)
}

fun List<HomeItem>.normalizeQuickPicksShelves(
    localizedQuickPicksTitle: String? = null,
): List<HomeItem> {
    if (isEmpty()) return this
    var winnerIdx = indexOfFirst { !it.isSyntheticQuickPicks && it.isQuickPicksShelf(localizedQuickPicksTitle) }
    if (winnerIdx < 0) {
        winnerIdx = indexOfFirst { it.isQuickPicksShelf(localizedQuickPicksTitle) }
    }
    return buildList(size) {
        if (winnerIdx >= 0) {
            add(this@normalizeQuickPicksShelves[winnerIdx])
        }
        for (i in this@normalizeQuickPicksShelves.indices) {
            if (i == winnerIdx) continue
            val item = this@normalizeQuickPicksShelves[i]
            val isDuplicateQuickPicks = item.isQuickPicksShelf(localizedQuickPicksTitle)
            val isEmptyQuickPicksStub =
                !item.hasPlayableSongs() &&
                    (isQuickPicksTitle(item.title, localizedQuickPicksTitle) || isQuickPicksStrapline(item.subtitle))
            if (!isDuplicateQuickPicks && !isEmptyQuickPicksStub) {
                add(item)
            }
        }
    }
}

fun List<HomeItem>.prioritizeQuickPicksFirst(
    localizedQuickPicksTitle: String? = null,
): List<HomeItem> = normalizeQuickPicksShelves(localizedQuickPicksTitle)

fun mergeHomeShelvesWithQuickPicks(
    existing: List<HomeItem>,
    incoming: List<HomeItem>,
    localizedQuickPicksTitle: String? = null,
): List<HomeItem> = (existing + incoming).normalizeQuickPicksShelves(localizedQuickPicksTitle)