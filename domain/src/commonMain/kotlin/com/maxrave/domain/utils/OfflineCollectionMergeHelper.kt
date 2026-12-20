package com.maxrave.domain.utils

import com.maxrave.domain.data.entities.DownloadState
import com.maxrave.domain.data.entities.SongEntity
import kotlin.math.abs

private val DEDUP_NOISE_BRACKET_REGEX =
    Regex(
        """\s*[\(\[](?:official\s*(?:music\s*)?(?:video|audio|lyric\s*video|visualizer)|lyric\s*video|lyrics?|visualizer|audio|hd|4k|remastered(?:\s+\d{4})?)[\)\]]""",
        RegexOption.IGNORE_CASE,
    )
private val DEDUP_MULTI_SPACE_REGEX = Regex("""\s+""")

/**
 * Normalizes a track title for conservative OMV/ATV duplicate detection across offline collections.
 */
fun normalizeTrackTitleForDedup(title: String): String =
    title
        .replace(DEDUP_NOISE_BRACKET_REGEX, " ")
        .replace(DEDUP_MULTI_SPACE_REGEX, " ")
        .trim()
        .lowercase()

/**
 * Returns true when two distinct `videoId`s likely represent the OMV and ATV variants of the
 * same recording (matching normalized title, overlapping artist or missing artist, and duration
 * within 15 seconds when both durations are known).
 */
fun isLikelyOmvAtvDuplicate(
    a: SongEntity,
    b: SongEntity,
): Boolean {
    if (a.videoId == b.videoId) return false
    val normA = normalizeTrackTitleForDedup(a.title)
    val normB = normalizeTrackTitleForDedup(b.title)
    if (normA.isBlank() || normA != normB) return false

    val artistsA =
        a.artistName
            .orEmpty()
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
    val artistsB =
        b.artistName
            .orEmpty()
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
    if (artistsA.isNotEmpty() && artistsB.isNotEmpty() && artistsA.intersect(artistsB).isEmpty()) {
        return false
    }

    if (a.durationSeconds > 0 && b.durationSeconds > 0) {
        if (abs(a.durationSeconds - b.durationSeconds) > 15) {
            return false
        }
    }
    return true
}

/**
 * Merges songs referenced by `AlbumEntity.tracks` with songs matched via `song.albumId`,
 * preserving caller order and avoiding duplicates (including OMV <-> ATV pairs).
 *
 * When a duplicate is found, a downloaded entry always wins; on ties, `MUSIC_VIDEO_TYPE_ATV`
 * wins over non-ATV; otherwise the existing entry is kept.
 */
fun mergeOfflineAlbumTracks(
    entityTrackSongs: List<SongEntity>,
    albumIdSongs: List<SongEntity>,
): List<SongEntity> {
    val result = mutableListOf<SongEntity>()
    val indexByVideoId = HashMap<String, Int>()

    for (song in entityTrackSongs) {
        val existingIdx = indexByVideoId[song.videoId]
        if (existingIdx != null) {
            if (shouldReplaceDuplicateSong(result[existingIdx], song)) {
                result[existingIdx] = song
            }
            continue
        }
        val dupIdx = result.indexOfFirst { isLikelyOmvAtvDuplicate(it, song) }
        if (dupIdx >= 0) {
            if (shouldReplaceDuplicateSong(result[dupIdx], song)) {
                indexByVideoId.remove(result[dupIdx].videoId)
                result[dupIdx] = song
                indexByVideoId[song.videoId] = dupIdx
            }
            continue
        }
        indexByVideoId[song.videoId] = result.size
        result.add(song)
    }

    for (candidate in albumIdSongs) {
        val existingIdx = indexByVideoId[candidate.videoId]
        if (existingIdx != null) {
            if (shouldReplaceDuplicateSong(result[existingIdx], candidate)) {
                result[existingIdx] = candidate
            }
            continue
        }
        val dupIdx = result.indexOfFirst { isLikelyOmvAtvDuplicate(it, candidate) }
        if (dupIdx >= 0) {
            if (shouldReplaceDuplicateSong(result[dupIdx], candidate)) {
                indexByVideoId.remove(result[dupIdx].videoId)
                result[dupIdx] = candidate
                indexByVideoId[candidate.videoId] = dupIdx
            }
            continue
        }
        indexByVideoId[candidate.videoId] = result.size
        result.add(candidate)
    }

    return result
}

private fun shouldReplaceDuplicateSong(
    existing: SongEntity,
    candidate: SongEntity,
): Boolean {
    val existingDownloaded = existing.downloadState == DownloadState.STATE_DOWNLOADED
    val candidateDownloaded = candidate.downloadState == DownloadState.STATE_DOWNLOADED
    if (candidateDownloaded != existingDownloaded) {
        return candidateDownloaded
    }
    val existingAtv = MusicVideoType.isAudio(existing.videoType)
    val candidateAtv = MusicVideoType.isAudio(candidate.videoType)
    if (candidateAtv != existingAtv) {
        return candidateAtv
    }
    return false
}

/**
 * Ensures [incomingSong] is linked in a collection's `tracks` list safely even when
 * [existingTrackIds] is empty/partial, replacing a stale OMV/ATV counterpart in-place instead of
 * creating duplicates.
 */
fun mergePlaylistTrackIds(
    existingTrackIds: List<String>,
    existingSongsById: Map<String, SongEntity>,
    incomingSong: SongEntity,
    fallbackTrackIds: List<String> = emptyList(),
): List<String> {
    val base =
        existingTrackIds
            .filter { it.isNotBlank() }
            .ifEmpty { fallbackTrackIds.filter { it.isNotBlank() } }
            .distinct()
            .toMutableList()
    if (incomingSong.videoId.isBlank()) return base
    if (incomingSong.videoId in base) return base

    val dupIdx =
        base.indexOfFirst { id ->
            existingSongsById[id]?.let { existing ->
                isLikelyOmvAtvDuplicate(existing, incomingSong)
            } == true
        }
    if (dupIdx >= 0) {
        val existing = existingSongsById[base[dupIdx]]
        if (existing == null || shouldReplaceDuplicateSong(existing, incomingSong) || MusicVideoType.isAudio(incomingSong.videoType)) {
            base[dupIdx] = incomingSong.videoId
        }
    } else {
        base.add(incomingSong.videoId)
    }
    return base
}

/**
 * Merges a freshly fetched page of playlist track IDs with previously cached IDs.
 * When [hasMoreContinuation] is true, cached IDs from subsequent pages are preserved so a page-1
 * refresh never drops offline tracks from pages 2+.
 */
fun mergePlaylistTracksPreservingTail(
    freshIds: List<String>,
    existingIds: List<String>,
    hasMoreContinuation: Boolean,
): List<String> {
    val distinctFresh = freshIds.filter { it.isNotBlank() }.distinct()
    if (!hasMoreContinuation) return distinctFresh
    val seen = distinctFresh.toHashSet()
    val tail = existingIds.filter { it.isNotBlank() && seen.add(it) }
    return if (tail.isEmpty()) distinctFresh else distinctFresh + tail
}
