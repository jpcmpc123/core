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

fun isClassicQuickPicksTitle(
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

fun isSongMixesTitle(title: String): Boolean {
    val trimmed = title.trim()
    if (trimmed.isEmpty()) return false
    return trimmed.contains("song mix", ignoreCase = true) ||
        trimmed.contains("mixes de músicas", ignoreCase = true) ||
        trimmed.contains("mixes de musicas", ignoreCase = true) ||
        trimmed.contains("mix de músicas", ignoreCase = true) ||
        trimmed.contains("mix de canciones", ignoreCase = true) ||
        trimmed.contains("mixes de canciones", ignoreCase = true) ||
        trimmed.contains("mix de titres", ignoreCase = true) ||
        trimmed.contains("titel-mixe", ignoreCase = true) ||
        trimmed.contains("song-mixe", ignoreCase = true) ||
        trimmed.contains("mix di brani", ignoreCase = true) ||
        trimmed.contains("mix lagu", ignoreCase = true) ||
        trimmed.contains("mixy utworów", ignoreCase = true) ||
        trimmed.contains("şarkı miks", ignoreCase = true) ||
        trimmed.contains("nummermix", ignoreCase = true) ||
        trimmed.contains("ソング ミックス", ignoreCase = true) ||
        trimmed.contains("노래 믹스", ignoreCase = true) ||
        trimmed.contains("миксы из треков", ignoreCase = true) ||
        trimmed.contains("mixy skladeb", ignoreCase = true)
}

fun isQuickPicksTitle(
    title: String,
    localizedQuickPicksTitle: String? = null,
): Boolean = isClassicQuickPicksTitle(title, localizedQuickPicksTitle)

fun isDailyDiscoverTitle(
    title: String,
    localizedDailyDiscoverTitle: String? = null,
): Boolean {
    val trimmed = title.trim()
    if (trimmed.isEmpty()) return false
    if (!localizedDailyDiscoverTitle.isNullOrBlank() && trimmed.equals(localizedDailyDiscoverTitle, ignoreCase = true)) {
        return true
    }
    return trimmed.contains("daily discover", ignoreCase = true) ||
        trimmed.contains("descobertas diárias", ignoreCase = true) ||
        trimmed.contains("descobertas diarias", ignoreCase = true) ||
        trimmed.contains("descoberta diária", ignoreCase = true) ||
        trimmed.contains("descoberta diaria", ignoreCase = true) ||
        trimmed.contains("descubrimiento diario", ignoreCase = true) ||
        trimmed.contains("descubrimientos diarios", ignoreCase = true) ||
        trimmed.contains("découvertes du jour", ignoreCase = true) ||
        trimmed.contains("tägliche entdeckungen", ignoreCase = true) ||
        trimmed.contains("scoperte del giorno", ignoreCase = true) ||
        trimmed.contains("penemuan harian", ignoreCase = true) ||
        trimmed.contains("codzienne odkrycia", ignoreCase = true) ||
        trimmed.contains("günlük keşif", ignoreCase = true) ||
        trimmed.contains("dagelijkse ontdekking", ignoreCase = true) ||
        trimmed.contains("khám phá hằng ngày", ignoreCase = true) ||
        trimmed.contains("khám phá hàng ngày", ignoreCase = true) ||
        trimmed.contains("デイリー ディスカバー", ignoreCase = true) ||
        trimmed.contains("오늘의 추천", ignoreCase = true) ||
        trimmed.contains("ежедневные открытия", ignoreCase = true) ||
        trimmed.contains("denní objevy", ignoreCase = true)
}

fun HomeItem.isDailyDiscoverShelf(localizedDailyDiscoverTitle: String? = null): Boolean {
    if (!hasPlayableSongs() || isSyntheticQuickPicks) return false
    return isDailyDiscoverTitle(title, localizedDailyDiscoverTitle)
}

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

fun HomeItem.isClassicQuickPicksShelf(localizedQuickPicksTitle: String? = null): Boolean {
    if (!hasPlayableSongs() || isSyntheticQuickPicks) return false
    if (isDailyDiscoverTitle(title)) return false
    return isClassicQuickPicksTitle(title, localizedQuickPicksTitle) || isQuickPicksStrapline(subtitle)
}

fun HomeItem.isSongMixesQuickPicksShelf(): Boolean {
    if (!hasPlayableSongs() || isSyntheticQuickPicks) return false
    if (!isSongMixesTitle(title)) return false
    val songCount = contents.count { !it?.videoId.isNullOrBlank() }
    return songCount >= 4 || itemsPerColumn == 4 || playAllEndpoint != null
}

fun HomeItem.isQuickPicksShelf(localizedQuickPicksTitle: String? = null): Boolean {
    if (!hasPlayableSongs()) return false
    if (isSyntheticQuickPicks) return true
    return isClassicQuickPicksShelf(localizedQuickPicksTitle) || isSongMixesQuickPicksShelf()
}

fun List<HomeItem>.normalizeQuickPicksShelves(
    localizedQuickPicksTitle: String? = null,
): List<HomeItem> {
    if (isEmpty()) return this
    var winnerIdx = indexOfFirst { it.isClassicQuickPicksShelf(localizedQuickPicksTitle) }
    if (winnerIdx < 0) {
        winnerIdx = indexOfFirst { it.isSongMixesQuickPicksShelf() }
    }
    if (winnerIdx < 0) {
        winnerIdx = indexOfFirst { it.isSyntheticQuickPicks && it.hasPlayableSongs() }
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
                    (isClassicQuickPicksTitle(item.title, localizedQuickPicksTitle) || isQuickPicksStrapline(item.subtitle))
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