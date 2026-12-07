package com.maxrave.data.repository

import com.maxrave.common.isLocalDeviceAudioId
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.model.home.Content
import com.maxrave.domain.data.model.home.HomeItem
import com.maxrave.domain.data.model.home.isClassicQuickPicksShelf
import com.maxrave.domain.data.model.home.isQuickPicksShelf
import com.maxrave.domain.data.model.home.isSongMixesQuickPicksShelf
import com.maxrave.domain.data.model.home.normalizeQuickPicksShelves
import com.maxrave.domain.data.model.searchResult.songs.Album
import com.maxrave.domain.data.model.searchResult.songs.Artist
import com.maxrave.domain.data.model.searchResult.songs.Thumbnail
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint
import com.maxrave.domain.data.type.RecentlyType
import com.maxrave.domain.utils.MusicVideoType
import com.maxrave.domain.utils.isLive
import com.maxrave.kotlinytmusicscraper.models.SongItem
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val CACHED_QUICK_PICKS_KEY = "cached_quick_picks_v3"
internal const val QUICK_PICKS_CACHE_TTL_MILLIS = 14L * 24 * 60 * 60 * 1000
internal const val MIN_QUICK_PICKS_ITEMS = 4
internal const val MAX_QUICK_PICKS_ITEMS = 20
private const val MAX_MULTI_RADIO_SEEDS = 3
private const val VIDEO_THUMBNAIL_ASPECT_THRESHOLD = 1.15f

private val quickPicksCacheJson =
    Json {
        ignoreUnknownKeys = true
    }

@Serializable
internal data class CachedQuickPickArtist(
    val id: String? = null,
    val name: String,
)

@Serializable
internal data class CachedQuickPickTrack(
    val videoId: String,
    val title: String,
    val artists: List<CachedQuickPickArtist> = emptyList(),
    val albumId: String? = null,
    val albumName: String? = null,
    val thumbnailUrl: String? = null,
    val isExplicit: Boolean = false,
    val videoType: String? = null,
)

@Serializable
internal data class CachedQuickPicksSnapshot(
    val accountKey: String,
    val cachedAtMs: Long,
    val items: List<CachedQuickPickTrack>,
)

internal data class QuickPicksFallbackResult(
    val shelf: HomeItem?,
    val sourceTag: String,
)

internal fun computeHomeAccountKey(
    cookie: String,
    pageId: String? = null,
    authUser: Int = 0,
): String {
    val trimmedCookie = cookie.trim()
    if (trimmedCookie.isEmpty()) return "signed_out"
    val cleanPageId = pageId?.trim().orEmpty()
    val seed =
        if (cleanPageId.isEmpty() && authUser == 0) {
            trimmedCookie
        } else {
            "$trimmedCookie|$cleanPageId|$authUser"
        }
    var hash = 0xcbf29ce484222325uL
    for (ch in seed) {
        hash = hash xor ch.code.toULong()
        hash *= 0x100000001b3uL
    }
    return "acc_${hash.toString(16)}"
}

internal fun encodeQuickPicksSnapshot(
    shelf: HomeItem,
    accountKey: String,
    nowMs: Long,
): String? {
    val tracks =
        shelf.contents
            .asSequence()
            .filterNotNull()
            .filter { isPlayableQuickPickTrack(it) }
            .distinctBy { it.videoId }
            .take(MAX_QUICK_PICKS_ITEMS)
            .map { content ->
                CachedQuickPickTrack(
                    videoId = content.videoId!!,
                    title = content.title,
                    artists =
                        content.artists
                            .orEmpty()
                            .filter { it.name.isNotBlank() }
                            .map { CachedQuickPickArtist(id = it.id, name = it.name) },
                    albumId = content.album?.id,
                    albumName = content.album?.name,
                    thumbnailUrl = content.thumbnails.lastOrNull()?.url,
                    isExplicit = content.isExplicit == true,
                    videoType = MusicVideoType.normalize(content.videoType),
                )
            }.toList()
    if (tracks.isEmpty()) return null
    return quickPicksCacheJson.encodeToString(
        CachedQuickPicksSnapshot(
            accountKey = accountKey,
            cachedAtMs = nowMs,
            items = tracks,
        ),
    )
}

internal fun decodeQuickPicksSnapshot(
    raw: String?,
    accountKey: String,
    nowMs: Long,
): List<Content> {
    if (raw.isNullOrBlank()) return emptyList()
    val snapshot = runCatching { quickPicksCacheJson.decodeFromString<CachedQuickPicksSnapshot>(raw) }.getOrNull() ?: return emptyList()
    if (snapshot.accountKey != accountKey) return emptyList()
    if (nowMs - snapshot.cachedAtMs > QUICK_PICKS_CACHE_TTL_MILLIS) return emptyList()
    return snapshot.items
        .asSequence()
        .filter { it.videoId.isNotBlank() && it.title.isNotBlank() && !isLocalDeviceAudioId(it.videoId) }
        .distinctBy { it.videoId }
        .map { item ->
            Content(
                album =
                    item.albumName?.takeIf { it.isNotBlank() }?.let { name ->
                        Album(id = item.albumId.orEmpty(), name = name)
                    },
                artists = item.artists.map { Artist(id = it.id, name = it.name) },
                description = null,
                isExplicit = item.isExplicit,
                playlistId = null,
                browseId = null,
                thumbnails =
                    item.thumbnailUrl
                        ?.takeIf { it.isNotBlank() }
                        ?.let { listOf(Thumbnail(544, it, 544)) }
                        ?: emptyList(),
                title = item.title,
                videoId = item.videoId,
                views = null,
                videoType = MusicVideoType.normalize(item.videoType),
            )
        }.filter { isPlayableQuickPickTrack(it) }
        .take(MAX_QUICK_PICKS_ITEMS)
        .toList()
}

private fun hasRectangularVideoThumbnail(thumbnails: List<Thumbnail>): Boolean {
    val sized =
        thumbnails.lastOrNull { it.width > 0 && it.height > 0 }
            ?: thumbnails.firstOrNull { it.width > 0 && it.height > 0 }
            ?: return false
    return sized.width.toFloat() / sized.height.toFloat() > VIDEO_THUMBNAIL_ASPECT_THRESHOLD
}

private fun isYouTubeVideoThumbnailUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    val lower = url.lowercase()
    return lower.contains("i.ytimg.com/vi/") ||
        lower.contains("i9.ytimg.com/vi/") ||
        lower.contains("img.youtube.com/vi/")
}

private fun looksLikeVideoViewCount(views: String?): Boolean {
    val normalized = views?.trim()?.lowercase() ?: return false
    if (normalized.isEmpty()) return false
    return normalized.contains("view") ||
        normalized.contains("visualiza") ||
        normalized.contains("vista") ||
        normalized.contains("aufruf") ||
        normalized.contains("vue") ||
        normalized.contains("просмотр") ||
        normalized.contains("回視聴") ||
        normalized.contains("조회수")
}

internal fun isPlayableQuickPickTrack(content: Content): Boolean {
    val videoId = content.videoId?.takeIf { it.isNotBlank() } ?: return false
    if (content.isLive || isLocalDeviceAudioId(videoId) || content.title.isBlank()) return false

    // Explicitly reject any YouTube-classified video or podcast (OMV, UGC, PODCAST, etc.).
    if (MusicVideoType.isVideoSong(content.videoType) || MusicVideoType.isPodcast(content.videoType)) {
        return false
    }

    // Explicitly accept tracks YouTube classified as official audio (ATV).
    if (MusicVideoType.isAudio(content.videoType)) {
        return true
    }

    // When YouTube omitted musicVideoType, reject items with unmistakable video signals:
    // 16:9 / 4:3 thumbnail aspect ratio, "views" label without an album, or raw ytimg video frame without an album.
    if (hasRectangularVideoThumbnail(content.thumbnails)) return false
    val hasAlbum = !content.album?.name.isNullOrBlank()
    if (!hasAlbum && looksLikeVideoViewCount(content.views)) return false
    val thumbUrl = content.thumbnails.lastOrNull()?.url
    if (!hasAlbum && isYouTubeVideoThumbnailUrl(thumbUrl)) return false

    return true
}

internal fun normalizeQuickPicksQueueItems(
    items: List<SongItem>,
    limit: Int,
): List<Content> {
    if (items.isEmpty() || limit <= 0) return emptyList()
    val result = ArrayList<Content>(minOf(items.size, limit))
    val seenIds = HashSet<String>()
    for (item in items) {
        if (result.size >= limit) break
        if (item.id.isBlank() || item.isLive) continue
        val audioCounterpart =
            item.counterpart?.takeIf {
                it.id.isNotBlank() && !it.isLive && MusicVideoType.isAudio(it.musicVideoType)
            }
        val resolved =
            when {
                MusicVideoType.isAudio(item.musicVideoType) -> item
                audioCounterpart != null -> audioCounterpart
                MusicVideoType.isVideoSong(item.musicVideoType) || MusicVideoType.isPodcast(item.musicVideoType) -> null
                else -> item
            } ?: continue
        if (!seenIds.add(resolved.id)) continue
        val mappedThumbnails =
            resolved.thumbnails
                ?.thumbnails
                ?.mapNotNull { t ->
                    t.url.takeIf { it.isNotBlank() }?.let { url ->
                        Thumbnail(
                            height = t.height ?: 0,
                            url = url,
                            width = t.width ?: 0,
                        )
                    }
                }.orEmpty()
                .ifEmpty {
                    resolved.thumbnail
                        .takeIf { it.isNotBlank() }
                        ?.let { listOf(Thumbnail(height = 544, url = it, width = 544)) }
                        .orEmpty()
                }
        val content =
            Content(
                album = resolved.album?.let { Album(id = it.id, name = it.name) },
                artists = resolved.artists.map { Artist(id = it.id, name = it.name) },
                description = null,
                isExplicit = resolved.explicit,
                playlistId = null,
                browseId = null,
                thumbnails = mappedThumbnails,
                title = resolved.title,
                videoId = resolved.id,
                views = null,
                durationSeconds = resolved.duration,
                videoType = MusicVideoType.normalize(resolved.musicVideoType),
                isLive = resolved.isLive,
            )
        if (isPlayableQuickPickTrack(content)) {
            result.add(content)
        }
    }
    return result
}

internal fun sanitizeNativeQuickPicksShelf(shelf: HomeItem): HomeItem? {
    val audioTracks =
        shelf.contents
            .asSequence()
            .filterNotNull()
            .filter { isPlayableQuickPickTrack(it) }
            .distinctBy { it.videoId }
            .toList()
    if (audioTracks.size < MIN_QUICK_PICKS_ITEMS) return null
    val updatedPlayAll =
        shelf.playAllEndpoint?.let { endpoint ->
            val endpointVideoId = endpoint.videoId
            if (!endpointVideoId.isNullOrBlank() && audioTracks.none { it.videoId == endpointVideoId }) {
                val firstAudioId = audioTracks.firstOrNull()?.videoId
                if (!firstAudioId.isNullOrBlank()) {
                    YouTubeWatchEndpoint(videoId = firstAudioId, playlistId = "RDAMVM$firstAudioId")
                } else {
                    null
                }
            } else {
                endpoint
            }
        }
    return shelf.copy(
        contents = audioTracks,
        playAllEndpoint = updatedPlayAll,
    )
}

internal data class NativeQuickPicksSelection(
    val sanitizedShelf: HomeItem,
    val sourceTag: String,
)

internal fun findWinningNativeQuickPicks(shelves: List<HomeItem>): NativeQuickPicksSelection? {
    for (shelf in shelves) {
        if (!shelf.isClassicQuickPicksShelf()) continue
        val sanitized = sanitizeNativeQuickPicksShelf(shelf) ?: continue
        val rawCount = shelf.contents.count { !it?.videoId.isNullOrBlank() }
        val cleanCount = sanitized.contents.size
        val dropped = (rawCount - cleanCount).coerceAtLeast(0)
        val tag =
            if (dropped > 0) {
                "native_classic:$cleanCount(droppedVideos=$dropped)"
            } else {
                "native_classic:$cleanCount"
            }
        return NativeQuickPicksSelection(sanitizedShelf = sanitized, sourceTag = tag)
    }
    for (shelf in shelves) {
        if (!shelf.isSongMixesQuickPicksShelf()) continue
        val sanitized = sanitizeNativeQuickPicksShelf(shelf) ?: continue
        val rawCount = shelf.contents.count { !it?.videoId.isNullOrBlank() }
        val cleanCount = sanitized.contents.size
        val dropped = (rawCount - cleanCount).coerceAtLeast(0)
        val tag =
            if (dropped > 0) {
                "native_song_mixes:$cleanCount(droppedVideos=$dropped)"
            } else {
                "native_song_mixes:$cleanCount"
            }
        return NativeQuickPicksSelection(sanitizedShelf = sanitized, sourceTag = tag)
    }
    return null
}

private fun Content.extractWatchPlaylistId(): String? =
    playEndpoint
        ?.playlistId
        ?.takeIf { it.isNotBlank() }
        ?: playlistId?.removePrefix("VL")?.takeIf { it.isNotBlank() }
        ?: browseId?.removePrefix("VL")?.takeIf { it.startsWith("RD") }

internal fun findSupermixPlaylistId(shelves: List<HomeItem>): String? {
    for (shelf in shelves) {
        for (item in shelf.contents) {
            if (item == null) continue
            if (item.title.contains("supermix", ignoreCase = true)) {
                item.extractWatchPlaylistId()?.let { return it }
            }
        }
    }
    for (shelf in shelves) {
        val t = shelf.title
        val isMixedShelf =
            t.contains("mixed for you", ignoreCase = true) ||
                t.contains("mixes para", ignoreCase = true) ||
                t.contains("mixtapes", ignoreCase = true) ||
                t.contains("para você", ignoreCase = true) ||
                t.contains("combinados", ignoreCase = true) ||
                t.contains("mix für dich", ignoreCase = true) ||
                t.contains("mélange", ignoreCase = true)
        if (!isMixedShelf) continue
        for (item in shelf.contents) {
            val pid = item?.extractWatchPlaylistId() ?: continue
            if (pid.startsWith("RDTMAK")) return pid
        }
    }
    return null
}

private fun isVideoOrPodcastHomeShelf(title: String): Boolean =
    title.contains("music video", ignoreCase = true) ||
        title.contains("videoclipe", ignoreCase = true) ||
        title.contains("video clip", ignoreCase = true) ||
        title.contains("videos for you", ignoreCase = true) ||
        title.contains("vídeos para você", ignoreCase = true) ||
        title.contains("vídeos musicais", ignoreCase = true) ||
        title.contains("videos musicales", ignoreCase = true) ||
        title.contains("vídeos recomendados", ignoreCase = true) ||
        title.contains("videos recomendados", ignoreCase = true) ||
        title.contains("musikvideo", ignoreCase = true) ||
        title.contains("live performance", ignoreCase = true) ||
        title.contains("apresentações ao vivo", ignoreCase = true) ||
        title.contains("shows ao vivo", ignoreCase = true) ||
        title.contains("shorts", ignoreCase = true) ||
        title.contains("podcast", ignoreCase = true) ||
        title.contains("episodes", ignoreCase = true) ||
        title.contains("episódios", ignoreCase = true) ||
        title.contains("shows for you", ignoreCase = true) ||
        title.contains("programas para você", ignoreCase = true)

private fun isEditorialOrGenericHomeShelf(title: String): Boolean =
    isVideoOrPodcastHomeShelf(title) ||
        title.contains("all-time essentials", ignoreCase = true) ||
        title.contains("essentials", ignoreCase = true) ||
        title.contains("hits atemporais", ignoreCase = true) ||
        title.contains("éxitos atemporales", ignoreCase = true) ||
        title.contains("covers e remixes", ignoreCase = true) ||
        title.contains("covers and remixes", ignoreCase = true) ||
        title.contains("covers y remixes", ignoreCase = true) ||
        title.contains("trending", ignoreCase = true) ||
        title.contains("em alta", ignoreCase = true) ||
        title.contains("playlists em destaque", ignoreCase = true) ||
        title.contains("featured playlists", ignoreCase = true) ||
        title.contains("recaps", ignoreCase = true) ||
        title.startsWith("especial ", ignoreCase = true) ||
        title.contains("new releases", ignoreCase = true) ||
        title.contains("lançamentos", ignoreCase = true) ||
        title.contains("from the community", ignoreCase = true) ||
        title.contains("da comunidade", ignoreCase = true) ||
        title.contains("charts", ignoreCase = true) ||
        title.contains("paradas", ignoreCase = true)

private fun personalizedShelfPriority(title: String): Int =
    when {
        title.contains("daily discover", ignoreCase = true) ||
            title.contains("descobertas", ignoreCase = true) -> 0
        title.contains("forgotten", ignoreCase = true) ||
            title.contains("esquecid", ignoreCase = true) ||
            title.contains("favoritos antigos", ignoreCase = true) -> 1
        title.contains("song mixes", ignoreCase = true) ||
            title.contains("mixes de músicas", ignoreCase = true) -> 2
        title.contains("listen again", ignoreCase = true) ||
            title.contains("ouvir novamente", ignoreCase = true) ||
            title.contains("ouvir de novo", ignoreCase = true) ||
            title.contains("volver a escuchar", ignoreCase = true) -> 3
        title.contains("from your library", ignoreCase = true) ||
            title.contains("sua biblioteca", ignoreCase = true) -> 4
        else -> 5
    }

private fun isListenAgainShelf(title: String): Boolean =
    title.contains("listen again", ignoreCase = true) ||
        title.contains("ouvir novamente", ignoreCase = true) ||
        title.contains("ouvir de novo", ignoreCase = true) ||
        title.contains("volver a escuchar", ignoreCase = true)

internal fun extractPersonalizedHomeSongBuckets(shelves: List<HomeItem>): List<List<Content>> {
    val ranked =
        shelves
            .asSequence()
            .filter { !it.isSyntheticQuickPicks && !isEditorialOrGenericHomeShelf(it.title) }
            .mapNotNull { shelf ->
                val songs =
                    shelf.contents
                        .asSequence()
                        .filterNotNull()
                        .filter { isPlayableQuickPickTrack(it) }
                        .distinctBy { it.videoId }
                        .toList()
                if (songs.isEmpty()) null else personalizedShelfPriority(shelf.title) to songs
            }.sortedBy { it.first }
            .map { it.second }
            .toList()
    return ranked
}

internal fun extractListenAgainTopIds(shelves: List<HomeItem>): Set<String> =
    shelves
        .asSequence()
        .filter { isListenAgainShelf(it.title) }
        .flatMap { it.contents.asSequence().filterNotNull() }
        .mapNotNull { it.videoId?.takeIf { id -> id.isNotBlank() } }
        .take(4)
        .toSet()

internal fun extractPlayableHomeSongs(
    shelves: List<HomeItem>,
    limit: Int = MAX_QUICK_PICKS_ITEMS,
): List<Content> {
    val seen = HashSet<String>()
    val result = ArrayList<Content>(limit)
    for (shelf in shelves) {
        if (shelf.isSyntheticQuickPicks || isVideoOrPodcastHomeShelf(shelf.title)) continue
        for (item in shelf.contents) {
            if (item == null || !isPlayableQuickPickTrack(item)) continue
            val videoId = item.videoId ?: continue
            if (seen.add(videoId)) {
                result.add(item)
                if (result.size >= limit) return result
            }
        }
    }
    return result
}

private fun primaryArtistKey(content: Content): String =
    content.artists
        ?.firstOrNull()
        ?.name
        ?.trim()
        ?.lowercase()
        .orEmpty()

private fun <T> List<T>.rotateFrom(offset: Int): List<T> {
    if (size <= 1) return this
    val shift = ((offset % size) + size) % size
    if (shift == 0) return this
    return subList(shift, size) + subList(0, shift)
}

internal fun interleaveWithArtistDiversity(
    buckets: List<List<Content>>,
    deprioritizedVideoIds: Set<String> = emptySet(),
    rotationIndex: Int = 0,
    limit: Int = MAX_QUICK_PICKS_ITEMS,
): List<Content> {
    val rotatedBuckets =
        buckets
            .map { bucket ->
                bucket
                    .filter { isPlayableQuickPickTrack(it) }
                    .distinctBy { it.videoId }
                    .rotateFrom(rotationIndex)
            }.filter { it.isNotEmpty() }
    if (rotatedBuckets.isEmpty()) return emptyList()

    val result = ArrayList<Content>(limit)
    val usedIds = HashSet<String>()
    val usedArtists = HashSet<String>()

    fun runPass(
        allowDeprioritized: Boolean,
        allowDuplicateArtists: Boolean,
    ) {
        if (result.size >= limit) return
        val maxLen = rotatedBuckets.maxOf { it.size }
        for (row in 0 until maxLen) {
            for (bucket in rotatedBuckets) {
                if (result.size >= limit) return
                val candidate = bucket.getOrNull(row) ?: continue
                val id = candidate.videoId ?: continue
                if (id in usedIds) continue
                if (!allowDeprioritized && id in deprioritizedVideoIds) continue
                val artistKey = primaryArtistKey(candidate)
                if (!allowDuplicateArtists && artistKey.isNotEmpty() && artistKey in usedArtists) continue
                usedIds.add(id)
                if (artistKey.isNotEmpty()) usedArtists.add(artistKey)
                result.add(candidate)
            }
        }
    }

    runPass(allowDeprioritized = false, allowDuplicateArtists = false)
    runPass(allowDeprioritized = true, allowDuplicateArtists = false)
    runPass(allowDeprioritized = true, allowDuplicateArtists = true)
    return result
}

internal fun pickDiverseRadioSeeds(
    personalizedBuckets: List<List<Content>>,
    fallbackPool: List<Content>,
    rotationIndex: Int,
    maxSeeds: Int = MAX_MULTI_RADIO_SEEDS,
): List<String> {
    val candidates =
        interleaveWithArtistDiversity(
            buckets = if (personalizedBuckets.isNotEmpty()) personalizedBuckets else listOf(fallbackPool),
            deprioritizedVideoIds = emptySet(),
            rotationIndex = rotationIndex,
            limit = maxSeeds * 3,
        )
    val seeds = ArrayList<String>(maxSeeds)
    val seenArtists = HashSet<String>()
    for (item in candidates) {
        if (seeds.size >= maxSeeds) break
        val id = item.videoId?.takeIf { it.isNotBlank() && !isLocalDeviceAudioId(it) } ?: continue
        val artist = primaryArtistKey(item)
        if (artist.isNotEmpty() && !seenArtists.add(artist)) continue
        seeds.add(id)
    }
    if (seeds.size < maxSeeds) {
        for (item in fallbackPool.filter { isPlayableQuickPickTrack(it) }.rotateFrom(rotationIndex)) {
            if (seeds.size >= maxSeeds) break
            val id = item.videoId?.takeIf { it.isNotBlank() && !isLocalDeviceAudioId(it) } ?: continue
            if (id !in seeds) seeds.add(id)
        }
    }
    return seeds
}

internal fun songEntityToQuickPickContent(entity: SongEntity): Content? {
    val videoId = entity.videoId.takeIf { it.isNotBlank() } ?: return null
    if (isLocalDeviceAudioId(videoId) || entity.isLive || entity.title.isBlank()) return null
    val names = entity.artistName.orEmpty()
    val ids = entity.artistId.orEmpty()
    val artists =
        names.mapIndexedNotNull { idx, name ->
            name.takeIf { it.isNotBlank() }?.let { Artist(id = ids.getOrNull(idx), name = it) }
        }
    val content =
        Content(
            album = entity.albumName?.takeIf { it.isNotBlank() }?.let { Album(id = entity.albumId.orEmpty(), name = it) },
            artists = artists,
            description = null,
            isExplicit = entity.isExplicit,
            playlistId = null,
            browseId = null,
            thumbnails =
                entity.thumbnails
                    ?.takeIf { it.isNotBlank() }
                    ?.let { listOf(Thumbnail(544, it, 544)) }
                    ?: emptyList(),
            title = entity.title,
            videoId = videoId,
            views = null,
            durationSeconds = entity.durationSeconds.takeIf { it > 0 },
            videoType = MusicVideoType.normalize(entity.videoType),
        )
    return content.takeIf { isPlayableQuickPickTrack(it) }
}

internal fun collectLocalFallbackSongs(
    recent: List<RecentlyType>,
    mostPlayed: List<SongEntity>,
    liked: List<SongEntity>,
    limit: Int = MAX_QUICK_PICKS_ITEMS,
): List<Content> {
    val seen = HashSet<String>()
    val result = ArrayList<Content>(limit)
    fun appendAll(entities: Iterable<SongEntity>) {
        for (entity in entities) {
            if (result.size >= limit) return
            val content = songEntityToQuickPickContent(entity) ?: continue
            val id = content.videoId ?: continue
            if (seen.add(id)) {
                result.add(content)
            }
        }
    }
    appendAll(recent.filterIsInstance<SongEntity>())
    appendAll(mostPlayed)
    appendAll(liked)
    return result
}

internal fun buildSyntheticQuickPicksShelf(
    tracks: List<Content>,
    seedVideoId: String?,
): HomeItem {
    val cleanTracks = tracks.filter { isPlayableQuickPickTrack(it) }.distinctBy { it.videoId }
    val resolvedSeed =
        seedVideoId
            ?.takeIf { id -> cleanTracks.any { it.videoId == id } }
            ?: cleanTracks.firstOrNull()?.videoId
    return HomeItem(
        contents = cleanTracks,
        title = "Quick picks",
        subtitle = "Start radio from a song",
        itemsPerColumn = 4,
        playAllEndpoint =
            resolvedSeed?.takeIf { it.isNotBlank() }?.let { id ->
                YouTubeWatchEndpoint(
                    videoId = id,
                    playlistId = "RDAMVM$id",
                )
            },
        isSyntheticQuickPicks = true,
    )
}

internal suspend fun resolveFallbackQuickPicks(
    shelves: List<HomeItem>,
    seedRotationIndex: Int,
    fetchSupermix: suspend (playlistId: String) -> List<Content> = { emptyList() },
    fetchRadio: suspend (seedVideoId: String) -> List<Content>,
    loadCached: suspend () -> List<Content>,
    loadLocalFallback: suspend () -> List<Content>,
): QuickPicksFallbackResult {
    var cachedLocalSongs: List<Content>? = null
    suspend fun getLocalSongs(): List<Content> =
        cachedLocalSongs ?: loadLocalFallback().also { cachedLocalSongs = it }

    val personalizedBuckets = extractPersonalizedHomeSongBuckets(shelves)
    val personalizedFlat = interleaveWithArtistDiversity(personalizedBuckets, rotationIndex = seedRotationIndex)
    val allHomeSongs = extractPlayableHomeSongs(shelves, limit = MAX_QUICK_PICKS_ITEMS * 2)
    val deprioritizedIds = extractListenAgainTopIds(shelves)

    // Layer 4A: My Supermix + personalized Home blend (~70% Supermix / ~30% personalized shelves)
    val supermixId = findSupermixPlaylistId(shelves)
    if (supermixId != null) {
        val supermixTracks =
            runCatching { fetchSupermix(supermixId) }
                .getOrDefault(emptyList())
                .filter { isPlayableQuickPickTrack(it) }
                .distinctBy { it.videoId }
        if (supermixTracks.size >= MIN_QUICK_PICKS_ITEMS) {
            val rotatedSupermix = supermixTracks.rotateFrom(seedRotationIndex * 4)
            val supermixA = rotatedSupermix.filterIndexed { idx, _ -> idx % 2 == 0 }
            val supermixB = rotatedSupermix.filterIndexed { idx, _ -> idx % 2 == 1 }
            val blended =
                interleaveWithArtistDiversity(
                    buckets =
                        if (personalizedFlat.isNotEmpty()) {
                            listOf(supermixA, supermixB, personalizedFlat)
                        } else {
                            listOf(rotatedSupermix)
                        },
                    deprioritizedVideoIds = deprioritizedIds,
                    rotationIndex = 0,
                    limit = MAX_QUICK_PICKS_ITEMS,
                )
            if (blended.size >= MIN_QUICK_PICKS_ITEMS) {
                return QuickPicksFallbackResult(
                    shelf = buildSyntheticQuickPicksShelf(blended, seedVideoId = blended.firstOrNull()?.videoId),
                    sourceTag = "supermix_blend:${blended.size}",
                )
            }
        }
    }

    // Layer 4B: Parallel multi-seed radio across up to 3 distinct artists/styles
    val fallbackSeedPool = if (allHomeSongs.isNotEmpty()) allHomeSongs else getLocalSongs()
    val seeds =
        pickDiverseRadioSeeds(
            personalizedBuckets = personalizedBuckets,
            fallbackPool = fallbackSeedPool,
            rotationIndex = seedRotationIndex,
            maxSeeds = MAX_MULTI_RADIO_SEEDS,
        )

    var partialRadio: List<Content> = emptyList()
    if (seeds.isNotEmpty()) {
        val radioBuckets =
            coroutineScope {
                seeds
                    .map { seed ->
                        async {
                            runCatching { fetchRadio(seed) }
                                .getOrDefault(emptyList())
                                .filter { isPlayableQuickPickTrack(it) }
                                .distinctBy { it.videoId }
                        }
                    }.awaitAll()
            }.filter { it.isNotEmpty() }

        if (radioBuckets.isNotEmpty()) {
            val interleavedRadio =
                interleaveWithArtistDiversity(
                    buckets =
                        if (personalizedFlat.isNotEmpty()) {
                            radioBuckets + listOf(personalizedFlat)
                        } else {
                            radioBuckets
                        },
                    deprioritizedVideoIds = deprioritizedIds,
                    rotationIndex = 0,
                    limit = MAX_QUICK_PICKS_ITEMS,
                )
            if (interleavedRadio.size >= MIN_QUICK_PICKS_ITEMS) {
                return QuickPicksFallbackResult(
                    shelf = buildSyntheticQuickPicksShelf(interleavedRadio, seedVideoId = seeds.firstOrNull()),
                    sourceTag = "multi_radio:${interleavedRadio.size}(seeds=${radioBuckets.size})",
                )
            }
            partialRadio = interleavedRadio
        }
    }

    // Layer 4C: Blend personalized Home shelves (or all Home audio songs if only generic shelves exist)
    val homeBlendBuckets =
        buildList {
            if (partialRadio.isNotEmpty()) add(partialRadio)
            if (personalizedBuckets.isNotEmpty()) {
                addAll(personalizedBuckets)
            } else if (allHomeSongs.isNotEmpty()) {
                add(allHomeSongs)
            }
        }
    val homeBlend =
        interleaveWithArtistDiversity(
            buckets = homeBlendBuckets,
            deprioritizedVideoIds = deprioritizedIds,
            rotationIndex = seedRotationIndex,
            limit = MAX_QUICK_PICKS_ITEMS,
        )
    if (homeBlend.size >= MIN_QUICK_PICKS_ITEMS) {
        return QuickPicksFallbackResult(
            shelf = buildSyntheticQuickPicksShelf(homeBlend, seedVideoId = homeBlend.firstOrNull()?.videoId),
            sourceTag = "home_blend:${homeBlend.size}",
        )
    }

    // Layer 4D: Cached snapshot for the current account
    val cached = loadCached().filter { isPlayableQuickPickTrack(it) }
    if (cached.isNotEmpty()) {
        val local = getLocalSongs()
        val withCache =
            interleaveWithArtistDiversity(
                buckets = listOf(partialRadio, homeBlend, cached, local),
                deprioritizedVideoIds = deprioritizedIds,
                rotationIndex = 0,
                limit = MAX_QUICK_PICKS_ITEMS,
            )
        if (withCache.isNotEmpty()) {
            return QuickPicksFallbackResult(
                shelf = buildSyntheticQuickPicksShelf(withCache, seedVideoId = withCache.firstOrNull()?.videoId),
                sourceTag = "cached_fallback:${withCache.size}",
            )
        }
    }

    // Layer 4E: Room local listening history / most played / liked audio songs
    val local = getLocalSongs()
    val localCombined =
        interleaveWithArtistDiversity(
            buckets = listOf(partialRadio, homeBlend, local),
            deprioritizedVideoIds = deprioritizedIds,
            rotationIndex = seedRotationIndex,
            limit = MAX_QUICK_PICKS_ITEMS,
        )
    if (localCombined.isNotEmpty()) {
        return QuickPicksFallbackResult(
            shelf = buildSyntheticQuickPicksShelf(localCombined, seedVideoId = localCombined.firstOrNull()?.videoId),
            sourceTag = "local_fallback:${localCombined.size}",
        )
    }

    return QuickPicksFallbackResult(shelf = null, sourceTag = "none")
}

internal fun finalizeHomeShelvesWithQuickPicks(
    shelves: List<HomeItem>,
    fallbackShelf: HomeItem?,
): List<HomeItem> {
    val sanitizedShelves =
        shelves.mapNotNull { shelf ->
            if (!shelf.isSyntheticQuickPicks && shelf.isQuickPicksShelf()) {
                sanitizeNativeQuickPicksShelf(shelf)
            } else {
                shelf
            }
        }
    val cleaned = sanitizedShelves.normalizeQuickPicksShelves()
    val hasNativeQuickPicks = cleaned.any { !it.isSyntheticQuickPicks && it.isQuickPicksShelf() }
    val withFallback =
        if (!hasNativeQuickPicks && fallbackShelf != null && fallbackShelf.isQuickPicksShelf()) {
            listOf(fallbackShelf) + cleaned.filterNot { it.isSyntheticQuickPicks }
        } else {
            cleaned
        }
    return withFallback.normalizeQuickPicksShelves()
}
