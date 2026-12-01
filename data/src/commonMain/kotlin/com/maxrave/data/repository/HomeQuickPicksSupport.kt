package com.maxrave.data.repository

import com.maxrave.common.isLocalDeviceAudioId
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.model.home.Content
import com.maxrave.domain.data.model.home.HomeItem
import com.maxrave.domain.data.model.home.isQuickPicksShelf
import com.maxrave.domain.data.model.home.isQuickPicksStrapline
import com.maxrave.domain.data.model.home.isQuickPicksTitle
import com.maxrave.domain.data.model.home.prioritizeQuickPicksFirst
import com.maxrave.domain.data.model.searchResult.songs.Album
import com.maxrave.domain.data.model.searchResult.songs.Artist
import com.maxrave.domain.data.model.searchResult.songs.Thumbnail
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint
import com.maxrave.domain.data.type.RecentlyType
import com.maxrave.domain.utils.isLive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val CACHED_QUICK_PICKS_KEY = "cached_quick_picks_v1"
internal const val QUICK_PICKS_CACHE_TTL_MILLIS = 14L * 24 * 60 * 60 * 1000
internal const val MIN_QUICK_PICKS_ITEMS = 4
internal const val MAX_QUICK_PICKS_ITEMS = 20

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

internal fun computeHomeAccountKey(cookie: String): String {
    val trimmed = cookie.trim()
    if (trimmed.isEmpty()) return "signed_out"
    var hash = 0xcbf29ce484222325uL
    for (ch in trimmed) {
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
            .filter { !it.videoId.isNullOrBlank() && !it.isLive && !isLocalDeviceAudioId(it.videoId!!) }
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
        .take(MAX_QUICK_PICKS_ITEMS)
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
            )
        }.toList()
}

internal fun extractPlayableHomeSongs(
    shelves: List<HomeItem>,
    limit: Int = MAX_QUICK_PICKS_ITEMS,
): List<Content> {
    val seen = HashSet<String>()
    val result = ArrayList<Content>(limit)
    for (shelf in shelves) {
        if (shelf.isSyntheticQuickPicks) continue
        for (item in shelf.contents) {
            val videoId = item?.videoId?.takeIf { it.isNotBlank() } ?: continue
            if (item.isLive || isLocalDeviceAudioId(videoId)) continue
            if (item.title.isBlank()) continue
            if (seen.add(videoId)) {
                result.add(item)
                if (result.size >= limit) return result
            }
        }
    }
    return result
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
    return Content(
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
        videoType = entity.videoType.takeIf { it.isNotBlank() },
    )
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
    val resolvedSeed = seedVideoId ?: tracks.firstOrNull()?.videoId
    return HomeItem(
        contents = tracks,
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
    fetchRadio: suspend (seedVideoId: String) -> List<Content>,
    loadCached: suspend () -> List<Content>,
    loadLocalFallback: suspend () -> List<Content>,
): QuickPicksFallbackResult {
    var cachedLocalSongs: List<Content>? = null
    suspend fun getLocalSongs(): List<Content> =
        cachedLocalSongs ?: loadLocalFallback().also { cachedLocalSongs = it }

    val homeSongs = extractPlayableHomeSongs(shelves, limit = MAX_QUICK_PICKS_ITEMS)
    val homeSeeds = homeSongs.mapNotNull { it.videoId?.takeIf { id -> id.isNotBlank() && !isLocalDeviceAudioId(id) } }.distinct()
    val seeds =
        if (homeSeeds.isNotEmpty()) {
            homeSeeds
        } else {
            getLocalSongs()
                .mapNotNull { it.videoId?.takeIf { id -> id.isNotBlank() && !isLocalDeviceAudioId(id) } }
                .distinct()
        }

    var partialRadio: List<Content> = emptyList()
    if (seeds.isNotEmpty()) {
        val poolSize = minOf(seeds.size, 6)
        val seed = seeds[seedRotationIndex.coerceAtLeast(0) % poolSize]
        val radioTracks =
            runCatching { fetchRadio(seed) }
                .getOrDefault(emptyList())
                .asSequence()
                .filter { !it.videoId.isNullOrBlank() && !it.isLive && !isLocalDeviceAudioId(it.videoId!!) && it.title.isNotBlank() }
                .distinctBy { it.videoId }
                .take(MAX_QUICK_PICKS_ITEMS)
                .toList()
        if (radioTracks.size >= MIN_QUICK_PICKS_ITEMS) {
            return QuickPicksFallbackResult(
                shelf = buildSyntheticQuickPicksShelf(radioTracks, seedVideoId = seed),
                sourceTag = "radio_fallback:${radioTracks.size}",
            )
        }
        partialRadio = radioTracks
    }

    val homeCombined = (partialRadio + homeSongs).distinctBy { it.videoId }.take(MAX_QUICK_PICKS_ITEMS)
    if (homeCombined.size >= MIN_QUICK_PICKS_ITEMS) {
        return QuickPicksFallbackResult(
            shelf = buildSyntheticQuickPicksShelf(homeCombined, seedVideoId = homeCombined.firstOrNull()?.videoId),
            sourceTag = "home_songs_fallback:${homeCombined.size}",
        )
    }

    val cached = loadCached()
    if (cached.isNotEmpty()) {
        val withCache = (partialRadio + homeSongs + cached).distinctBy { it.videoId }.take(MAX_QUICK_PICKS_ITEMS)
        val finalWithCache =
            if (withCache.size >= MIN_QUICK_PICKS_ITEMS) {
                withCache
            } else {
                (withCache + getLocalSongs()).distinctBy { it.videoId }.take(MAX_QUICK_PICKS_ITEMS)
            }
        return QuickPicksFallbackResult(
            shelf = buildSyntheticQuickPicksShelf(finalWithCache, seedVideoId = finalWithCache.firstOrNull()?.videoId),
            sourceTag = "cached_fallback:${finalWithCache.size}",
        )
    }

    val localCombined = (partialRadio + homeSongs + getLocalSongs()).distinctBy { it.videoId }.take(MAX_QUICK_PICKS_ITEMS)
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
    val cleaned =
        shelves.filterNot { shelf ->
            // Drop any empty shelf that pretended to be Quick picks so it doesn't shadow fallback.
            !shelf.isQuickPicksShelf() &&
                (isQuickPicksTitle(shelf.title) || isQuickPicksStrapline(shelf.subtitle))
        }
    val hasNativeQuickPicks = cleaned.any { !it.isSyntheticQuickPicks && it.isQuickPicksShelf() }
    val withFallback =
        if (!hasNativeQuickPicks && fallbackShelf != null && fallbackShelf.isQuickPicksShelf()) {
            listOf(fallbackShelf) + cleaned.filterNot { it.isSyntheticQuickPicks }
        } else {
            cleaned
        }
    return withFallback.prioritizeQuickPicksFirst()
}
