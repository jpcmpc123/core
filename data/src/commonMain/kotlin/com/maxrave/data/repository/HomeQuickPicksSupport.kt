package com.maxrave.data.repository

import com.maxrave.common.isLocalDeviceAudioId
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.model.home.Content
import com.maxrave.domain.data.model.home.HomeItem
import com.maxrave.domain.data.model.home.isQuickPicksShelf
import com.maxrave.domain.data.model.home.normalizeQuickPicksShelves
import com.maxrave.domain.data.model.searchResult.songs.Album
import com.maxrave.domain.data.model.searchResult.songs.Artist
import com.maxrave.domain.data.model.searchResult.songs.Thumbnail
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint
import com.maxrave.domain.data.type.RecentlyType
import com.maxrave.domain.utils.isLive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val CACHED_QUICK_PICKS_KEY = "cached_quick_picks_v2"
internal const val QUICK_PICKS_CACHE_TTL_MILLIS = 14L * 24 * 60 * 60 * 1000
internal const val MIN_QUICK_PICKS_ITEMS = 4
internal const val MAX_QUICK_PICKS_ITEMS = 20
private const val MAX_MULTI_RADIO_SEEDS = 3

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

private fun isPlayableQuickPickTrack(content: Content): Boolean {
    val videoId = content.videoId?.takeIf { it.isNotBlank() } ?: return false
    return !content.isLive && !isLocalDeviceAudioId(videoId) && content.title.isNotBlank()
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

private fun isEditorialOrGenericHomeShelf(title: String): Boolean =
    title.contains("all-time essentials", ignoreCase = true) ||
        title.contains("essentials", ignoreCase = true) ||
        title.contains("shorts", ignoreCase = true) ||
        title.contains("new releases", ignoreCase = true) ||
        title.contains("lançamentos", ignoreCase = true) ||
        title.contains("from the community", ignoreCase = true) ||
        title.contains("da comunidade", ignoreCase = true) ||
        title.contains("live performances", ignoreCase = true) ||
        title.contains("charts", ignoreCase = true) ||
        title.contains("paradas", ignoreCase = true)

private fun personalizedShelfPriority(title: String): Int =
    when {
        title.contains("daily discover", ignoreCase = true) ||
            title.contains("descobertas", ignoreCase = true) -> 0
        title.contains("forgotten", ignoreCase = true) ||
            title.contains("esquecid", ignoreCase = true) -> 1
        title.contains("song mixes", ignoreCase = true) ||
            title.contains("mixes de músicas", ignoreCase = true) -> 2
        title.contains("listen again", ignoreCase = true) ||
            title.contains("ouvir novamente", ignoreCase = true) -> 3
        title.contains("from your library", ignoreCase = true) ||
            title.contains("sua biblioteca", ignoreCase = true) -> 4
        else -> 5
    }

private fun isListenAgainShelf(title: String): Boolean =
    title.contains("listen again", ignoreCase = true) ||
        title.contains("ouvir novamente", ignoreCase = true) ||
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
        if (shelf.isSyntheticQuickPicks) continue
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
        for (item in fallbackPool.rotateFrom(rotationIndex)) {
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

    // Layer 4C: Blend personalized Home shelves (or all Home songs if only generic shelves exist)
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
    val cached = loadCached()
    if (cached.isNotEmpty()) {
        val local = getLocalSongs()
        val withCache =
            interleaveWithArtistDiversity(
                buckets = listOf(partialRadio, homeBlend, cached, local),
                deprioritizedVideoIds = deprioritizedIds,
                rotationIndex = 0,
                limit = MAX_QUICK_PICKS_ITEMS,
            )
        return QuickPicksFallbackResult(
            shelf = buildSyntheticQuickPicksShelf(withCache, seedVideoId = withCache.firstOrNull()?.videoId),
            sourceTag = "cached_fallback:${withCache.size}",
        )
    }

    // Layer 4E: Room local listening history / most played / liked songs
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
    val cleaned = shelves.normalizeQuickPicksShelves()
    val hasNativeQuickPicks = cleaned.any { !it.isSyntheticQuickPicks && it.isQuickPicksShelf() }
    val withFallback =
        if (!hasNativeQuickPicks && fallbackShelf != null && fallbackShelf.isQuickPicksShelf()) {
            listOf(fallbackShelf) + cleaned.filterNot { it.isSyntheticQuickPicks }
        } else {
            cleaned
        }
    return withFallback.normalizeQuickPicksShelves()
}
