package com.maxrave.data.repository

import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.manager.DataStoreManager.Values.FALSE
import com.maxrave.domain.manager.DataStoreManager.Values.TRUE
import com.maxrave.domain.utils.MusicVideoType
import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.WatchEndpoint
import com.maxrave.kotlinytmusicscraper.pages.NextResult
import com.maxrave.logger.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

private const val RADIO_FILTER_TAG = "RadioTrackFilter"

/**
 * Pure counterpart / radio-audio filtering pass.
 *
 * Kept pure so unit tests can verify every combination without needing DataStore plumbing.
 */
internal fun List<SongItem>.preferAudioVariant(
    isRadio: Boolean,
    radioAudioOnly: Boolean,
    watchVideoInsteadOfPlayingAudio: Boolean,
): List<SongItem> {
    val radioOnly = isRadio && radioAudioOnly
    val swapCounterpartOnly = !radioOnly && !watchVideoInsteadOfPlayingAudio
    if (!radioOnly && !swapCounterpartOnly) return this
    val songs =
        mapNotNull { item ->
            if (MusicVideoType.isVideoSong(item.musicVideoType)) {
                val audioCounterpart =
                    item.counterpart?.takeIf { MusicVideoType.isAudio(it.musicVideoType) }
                when {
                    audioCounterpart != null -> audioCounterpart
                    radioOnly -> null
                    else -> item
                }
            } else {
                item
            }
        }.distinctBy { it.id }
    val swapped = count { MusicVideoType.isVideoSong(it.musicVideoType) && MusicVideoType.isAudio(it.counterpart?.musicVideoType) }
    Logger.d(RADIO_FILTER_TAG, "Audio variant pass (radioOnly=$radioOnly): $size rows, $swapped swapped to song, ${songs.size} kept")
    return songs.ifEmpty { this }
}

/**
 * Removes tracks tagged as explicit when `explicitContentEnabled` is off.
 *
 * Deliberately has NO `.ifEmpty { this }` fallback: when every track on a page is explicit and
 * explicit content is disabled, returning an empty list prevents leaking blocked tracks into the
 * queue.
 */
internal fun List<SongItem>.filterExplicit(explicitContentEnabled: Boolean): List<SongItem> =
    if (explicitContentEnabled) {
        this
    } else {
        filterNot { it.explicit }
    }

/**
 * Applies audio-variant resolution first (since swapping an OMV row for its ATV counterpart can reveal
 * or clear an explicit badge), and then strips explicit tracks when blocked.
 */
internal fun List<SongItem>.filterRadioItems(
    isRadio: Boolean,
    radioAudioOnly: Boolean,
    watchVideoInsteadOfPlayingAudio: Boolean,
    explicitContentEnabled: Boolean,
): List<SongItem> =
    preferAudioVariant(
        isRadio = isRadio,
        radioAudioOnly = radioAudioOnly,
        watchVideoInsteadOfPlayingAudio = watchVideoInsteadOfPlayingAudio,
    ).filterExplicit(explicitContentEnabled)

internal suspend fun List<SongItem>.preferAudioVariant(
    dataStoreManager: DataStoreManager,
    isRadio: Boolean,
): List<SongItem> {
    val radioAudioOnly = dataStoreManager.radioAudioOnly.first() == TRUE
    val watchVideo = dataStoreManager.watchVideoInsteadOfPlayingAudio.first() == TRUE
    return preferAudioVariant(
        isRadio = isRadio,
        radioAudioOnly = radioAudioOnly,
        watchVideoInsteadOfPlayingAudio = watchVideo,
    )
}

internal suspend fun List<SongItem>.filterExplicitIfDisabled(
    dataStoreManager: DataStoreManager,
): List<SongItem> {
    val explicitEnabled = dataStoreManager.explicitContentEnabled.first() != FALSE
    return filterExplicit(explicitEnabled)
}

internal suspend fun List<SongItem>.filterRadioItems(
    dataStoreManager: DataStoreManager,
    isRadio: Boolean,
): List<SongItem> {
    val radioAudioOnly = dataStoreManager.radioAudioOnly.first() == TRUE
    val watchVideo = dataStoreManager.watchVideoInsteadOfPlayingAudio.first() == TRUE
    val explicitEnabled = dataStoreManager.explicitContentEnabled.first() != FALSE
    return filterRadioItems(
        isRadio = isRadio,
        radioAudioOnly = radioAudioOnly,
        watchVideoInsteadOfPlayingAudio = watchVideo,
        explicitContentEnabled = explicitEnabled,
    )
}

/**
 * Fetches radio tracks for a single song click in 1 round-trip via `RDAMVM<videoId>`, falling back
 * to `WatchEndpoint(videoId)` (`automixPreviewVideoRenderer`) if the direct request fails or returns
 * no candidates besides the seed track.
 *
 * Non-seed check happens BEFORE [filterExplicit] so a 100%-explicit response still completes in
 * 1 round-trip with an empty track list and preserved continuation token rather than triggering a
 * redundant fallback call.
 */
internal suspend fun fetchRelatedTracksWithFallback(
    videoId: String,
    radioAudioOnly: Boolean,
    watchVideoInsteadOfPlayingAudio: Boolean,
    explicitContentEnabled: Boolean,
    fetchNext: suspend (WatchEndpoint) -> Result<NextResult>,
): Result<Pair<List<SongItem>, String?>> {
    val directResult = fetchNext(WatchEndpoint(videoId = videoId, playlistId = "RDAMVM$videoId"))
    val directError = directResult.exceptionOrNull()
    if (directError is CancellationException) throw directError

    val directNext = directResult.getOrNull()
    val directCandidates =
        directNext
            ?.items
            ?.filter { it.id != videoId }
            ?.distinctBy { it.id }
            .orEmpty()
    if (directNext != null && directCandidates.isNotEmpty()) {
        val filtered =
            directCandidates.filterRadioItems(
                isRadio = true,
                radioAudioOnly = radioAudioOnly,
                watchVideoInsteadOfPlayingAudio = watchVideoInsteadOfPlayingAudio,
                explicitContentEnabled = explicitContentEnabled,
            )
        return Result.success(filtered to directNext.continuation)
    }

    val fallbackResult = fetchNext(WatchEndpoint(videoId = videoId))
    val fallbackError = fallbackResult.exceptionOrNull()
    if (fallbackError is CancellationException) throw fallbackError

    val fallbackNext = fallbackResult.getOrNull()
    if (fallbackNext != null) {
        val filtered =
            fallbackNext.items
                .filter { it.id != videoId }
                .distinctBy { it.id }
                .filterRadioItems(
                    isRadio = true,
                    radioAudioOnly = radioAudioOnly,
                    watchVideoInsteadOfPlayingAudio = watchVideoInsteadOfPlayingAudio,
                    explicitContentEnabled = explicitContentEnabled,
                )
        return Result.success(filtered to fallbackNext.continuation)
    }

    if (directNext != null) {
        return Result.success(emptyList<SongItem>() to directNext.continuation)
    }

    return Result.failure(fallbackError ?: directError ?: IllegalStateException("Failed to fetch related tracks"))
}
