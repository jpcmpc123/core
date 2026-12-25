package com.maxrave.data.repository

import com.maxrave.data.db.datasource.LocalDataSource
import com.maxrave.data.mapping.toHomeContent
import com.maxrave.data.parser.parseChart
import com.maxrave.data.parser.parseGenreObject
import com.maxrave.data.parser.parseMixedContent
import com.maxrave.data.parser.parseMoodsMomentObject
import com.maxrave.data.parser.parseNewRelease
import com.maxrave.domain.data.model.home.BrowsePage
import com.maxrave.domain.data.model.home.Content
import com.maxrave.domain.data.model.home.HomeItem
import com.maxrave.domain.data.model.home.chart.Chart
import com.maxrave.domain.data.model.home.isQuickPicksShelf
import com.maxrave.domain.data.model.mood.Mood
import com.maxrave.domain.data.model.mood.MoodItem
import com.maxrave.domain.data.model.mood.MoodSection
import com.maxrave.domain.data.model.mood.genre.GenreObject
import com.maxrave.domain.data.model.mood.moodmoments.MoodsMomentObject
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.repository.HomeRepository
import com.maxrave.domain.utils.Resource
import com.maxrave.kotlinytmusicscraper.YouTube
import com.maxrave.kotlinytmusicscraper.models.WatchEndpoint
import com.maxrave.logger.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * One resolved category cover plus when it was fetched.
 *
 * Kept with a timestamp because the cover is whatever playlist YouTube happened to rank first in
 * that category — it drifts, so a cached copy should expire rather than stick forever.
 */
@Serializable
private data class MoodArtwork(
    val url: String,
    val cachedAt: Long,
) {
    @OptIn(ExperimentalTime::class)
    fun isStale(): Boolean = Clock.System.now().toEpochMilliseconds() - cachedAt > MOOD_ARTWORK_TTL_MILLIS
}

private const val MOOD_ARTWORK_TTL_MILLIS = 7L * 24 * 60 * 60 * 1000

@OptIn(ExperimentalTime::class)
internal class HomeRepositoryImpl(
    private val dataStoreManager: DataStoreManager,
    private val youTube: YouTube,
    private val localDataSource: LocalDataSource,
) : HomeRepository {
    /**
     * Same posture as the Room converters: a cache written by an older build must not crash the
     * app after the model gains a field, so unknown keys are dropped rather than rejected.
     */
    private val moodJson =
        Json {
            ignoreUnknownKeys = true
        }

    @Volatile
    private var fallbackSeedCursor: Int = 0

    override fun getHomeData(
        params: String?,
        viewString: String,
        songString: String,
    ): Flow<Resource<Triple<String?, List<HomeItem>, String?>>> =
        flow {
            runCatching {
                val limit = dataStoreManager.homeLimit.first()
                // Apply the stored login cookie, Brand Account pageId/authUser, dataSyncId,
                // visitorData, and locale before asking for Home so cold-start loads never race
                // CommonRepositoryImpl's background collectors.
                ensureYouTubeAuthReady(dataStoreManager, youTube)
                val storedCookie = dataStoreManager.cookie.first()
                val accountKey =
                    computeHomeAccountKey(
                        cookie = storedCookie,
                        pageId = dataStoreManager.pageId.first(),
                        authUser = dataStoreManager.authUser.first(),
                    )
                youTube
                    .customQuery(browseId = "FEmusic_home", params = params)
                    .onSuccess { result ->
                        val list: ArrayList<HomeItem> = arrayListOf()
                        if (result.contents
                                ?.singleColumnBrowseResultsRenderer
                                ?.tabs
                                ?.firstOrNull()
                                ?.tabRenderer
                                ?.content
                                ?.sectionListRenderer
                                ?.contents
                                ?.firstOrNull()
                                ?.musicCarouselShelfRenderer
                                ?.header
                                ?.musicCarouselShelfBasicHeaderRenderer
                                ?.strapline
                                ?.runs
                                ?.firstOrNull()
                                ?.text != null
                        ) {
                            val accountName =
                                result.contents
                                    ?.singleColumnBrowseResultsRenderer
                                    ?.tabs
                                    ?.firstOrNull()
                                    ?.tabRenderer
                                    ?.content
                                    ?.sectionListRenderer
                                    ?.contents
                                    ?.firstOrNull()
                                    ?.musicCarouselShelfRenderer
                                    ?.header
                                    ?.musicCarouselShelfBasicHeaderRenderer
                                    ?.strapline
                                    ?.runs
                                    ?.firstOrNull()
                                    ?.text ?: ""
                            val accountThumbUrl =
                                result.contents
                                    ?.singleColumnBrowseResultsRenderer
                                    ?.tabs
                                    ?.firstOrNull()
                                    ?.tabRenderer
                                    ?.content
                                    ?.sectionListRenderer
                                    ?.contents
                                    ?.firstOrNull()
                                    ?.musicCarouselShelfRenderer
                                    ?.header
                                    ?.musicCarouselShelfBasicHeaderRenderer
                                    ?.thumbnail
                                    ?.musicThumbnailRenderer
                                    ?.thumbnail
                                    ?.thumbnails
                                    ?.firstOrNull()
                                    ?.url
                                    ?.replace("s88", "s352") ?: ""
                            if (accountName != "" && accountThumbUrl != "") {
                                dataStoreManager.putString("AccountName", accountName)
                                dataStoreManager.putString("AccountThumbUrl", accountThumbUrl)
                            }
                        }
                        var continueParam =
                            result.contents
                                ?.singleColumnBrowseResultsRenderer
                                ?.tabs
                                ?.firstOrNull()
                                ?.tabRenderer
                                ?.content
                                ?.sectionListRenderer
                                ?.continuations
                                ?.firstOrNull()
                                ?.nextContinuationData
                                ?.continuation
                        val data =
                            result.contents
                                ?.singleColumnBrowseResultsRenderer
                                ?.tabs
                                ?.firstOrNull()
                                ?.tabRenderer
                                ?.content
                                ?.sectionListRenderer
                                ?.contents
                        list.addAll(
                            parseMixedContent(
                                data,
                                viewString,
                                songString,
                            ),
                        )
                        // YouTube frequently places Quick picks or Song mixes ("Mixes de músicas")
                        // on page 1 or an early continuation page. On the main Home feed (params == null),
                        // prefetch up to MAX_QUICK_PICKS_PREFETCH_PAGES until a valid audio-only native shelf
                        // is available so it loads and renders first while the QuickPicks shimmer is visible.
                        var prefetchPages = 0
                        if (params == null && findWinningNativeQuickPicks(list) == null) {
                            while (continueParam != null &&
                                prefetchPages < MAX_QUICK_PICKS_PREFETCH_PAGES &&
                                findWinningNativeQuickPicks(list) == null
                            ) {
                                prefetchPages++
                                var fetchedContinue = false
                                var lastError: Throwable? = null
                                for (attempt in 0..1) {
                                    youTube
                                        .customQuery(browseId = "", continuation = continueParam)
                                        .onSuccess { response ->
                                            fetchedContinue = true
                                            continueParam =
                                                response.continuationContents
                                                    ?.sectionListContinuation
                                                    ?.continuations
                                                    ?.firstOrNull()
                                                    ?.nextContinuationData
                                                    ?.continuation
                                            val dataContinue =
                                                response.continuationContents?.sectionListContinuation?.contents
                                            list.addAll(
                                                parseMixedContent(
                                                    dataContinue,
                                                    viewString,
                                                    songString,
                                                ),
                                            )
                                        }.onFailure { err ->
                                            if (err is CancellationException) throw err
                                            lastError = err
                                        }
                                    if (fetchedContinue) break
                                    if (attempt == 0) {
                                        Logger.w(
                                            "Home",
                                            "Prefetch page $prefetchPages failed (${lastError?.message}); retrying once",
                                        )
                                        delay(250)
                                    }
                                }
                                if (!fetchedContinue) {
                                    Logger.w(
                                        "Home",
                                        "Stopping Quick picks prefetch on page $prefetchPages: ${lastError?.message}",
                                    )
                                    break
                                }
                            }
                        }
                        val nativeSelection = findWinningNativeQuickPicks(list)
                        val quickPicksSource: String
                        val prioritized: List<HomeItem>
                        if (nativeSelection != null) {
                            val nativeQuickPicks = nativeSelection.sanitizedShelf
                            persistQuickPicksSnapshot(nativeQuickPicks, accountKey)
                            quickPicksSource = nativeSelection.sourceTag
                            prioritized = finalizeHomeShelvesWithQuickPicks(list, fallbackShelf = null)
                        } else if (params == null) {
                            val cursor = fallbackSeedCursor
                            fallbackSeedCursor = (cursor + 1) and 0x7fffffff
                            val fallback =
                                resolveFallbackQuickPicks(
                                    shelves = list,
                                    seedRotationIndex = cursor,
                                    fetchSupermix = { playlistId -> fetchSupermixTracks(playlistId) },
                                    fetchRadio = { seed -> fetchQuickPicksRadio(seed) },
                                    loadCached = { loadCachedQuickPicks(accountKey) },
                                    loadLocalFallback = { loadLocalFallbackQuickPicks() },
                                )
                            quickPicksSource = fallback.sourceTag
                            prioritized = finalizeHomeShelvesWithQuickPicks(list, fallbackShelf = fallback.shelf)
                        } else {
                            quickPicksSource = "skipped_mood"
                            prioritized = finalizeHomeShelvesWithQuickPicks(list, fallbackShelf = null)
                        }
                        Logger.i(
                            "Home",
                            "Loaded ${prioritized.size} shelves (params=${params != null}, prefetchPages=$prefetchPages, quickPicks=$quickPicksSource, titles=${prioritized.map { it.title }})",
                        )
                        val background = result.background?.musicThumbnailRenderer?.getThumbnailUrl()
                        emit(Resource.Success(Triple(continueParam, prioritized, background)))
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        emit(Resource.Error<Triple<String?, List<HomeItem>, String?>>(error.message.toString()))
                    }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                emit(Resource.Error<Triple<String?, List<HomeItem>, String?>>(error.message.toString()))
            }
        }.flowOn(Dispatchers.IO)

    private suspend fun fetchSupermixTracks(playlistId: String): List<Content> =
        withTimeoutOrNull(QUICK_PICKS_SUPERMIX_TIMEOUT_MS) {
            val rawItems =
                youTube
                    .next(WatchEndpoint(playlistId = playlistId))
                    .getOrNull()
                    ?.items
                    .orEmpty()
            normalizeQuickPicksQueueItems(rawItems, limit = MAX_QUICK_PICKS_ITEMS * 2)
        }.orEmpty()

    private suspend fun fetchQuickPicksRadio(seedVideoId: String): List<Content> =
        withTimeoutOrNull(QUICK_PICKS_RADIO_TIMEOUT_MS) {
            val rawItems =
                youTube
                    .next(WatchEndpoint(videoId = seedVideoId))
                    .getOrNull()
                    ?.items
                    .orEmpty()
            normalizeQuickPicksQueueItems(rawItems, limit = MAX_QUICK_PICKS_ITEMS)
        }.orEmpty()

    private suspend fun persistQuickPicksSnapshot(
        shelf: HomeItem,
        accountKey: String,
    ) {
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val encoded = encodeQuickPicksSnapshot(shelf, accountKey, nowMs) ?: return
        runCatching { dataStoreManager.putString(CACHED_QUICK_PICKS_KEY, encoded) }
            .onFailure { e ->
                if (e is CancellationException) throw e
                Logger.w("Home", "Failed to save Quick picks cache: ${e.message}")
            }
    }

    private suspend fun loadCachedQuickPicks(accountKey: String): List<Content> =
        runCatching {
            val raw = dataStoreManager.getString(CACHED_QUICK_PICKS_KEY).first()
            decodeQuickPicksSnapshot(raw, accountKey, Clock.System.now().toEpochMilliseconds())
        }.getOrDefault(emptyList())

    private suspend fun loadLocalFallbackQuickPicks(): List<Content> =
        runCatching {
            val recent = runCatching { localDataSource.getAllRecentData() }.getOrDefault(emptyList())
            val mostPlayed = runCatching { localDataSource.getMostPlayedSongs().first() }.getOrDefault(emptyList())
            val liked = runCatching { localDataSource.getLikedSongs(limit = MAX_QUICK_PICKS_ITEMS, offset = 0) }.getOrDefault(emptyList())
            collectLocalFallbackSongs(recent = recent, mostPlayed = mostPlayed, liked = liked, limit = MAX_QUICK_PICKS_ITEMS)
        }.getOrDefault(emptyList())

    private companion object {
        const val MAX_QUICK_PICKS_PREFETCH_PAGES = 6
        const val QUICK_PICKS_SUPERMIX_TIMEOUT_MS = 3_000L
        const val QUICK_PICKS_RADIO_TIMEOUT_MS = 3_500L
    }

    override fun getHomeDataContinue(
        continueParam: String,
        viewString: String,
        songString: String
    ): Flow<Resource<Pair<String?, List<HomeItem>>>> = flow {
        runCatching {
            youTube
                .customQuery(browseId = "", continuation = continueParam)
                .onSuccess { response ->
                    val newContinueParam =
                        response.continuationContents
                            ?.sectionListContinuation
                            ?.continuations
                            ?.firstOrNull()
                            ?.nextContinuationData
                            ?.continuation
                    Logger.d("Repository", "continueParam: $continueParam")
                    val dataContinue =
                        response.continuationContents?.sectionListContinuation?.contents
                    val list =
                        parseMixedContent(
                            dataContinue,
                            viewString,
                            songString,
                        ).mapNotNull { shelf ->
                            if (!shelf.isSyntheticQuickPicks && shelf.isQuickPicksShelf()) {
                                sanitizeNativeQuickPicksShelf(shelf)
                            } else {
                                shelf
                            }
                        }
                    val nativeSelection = findWinningNativeQuickPicks(list)
                    if (nativeSelection != null) {
                        val accountKey =
                            computeHomeAccountKey(
                                cookie = dataStoreManager.cookie.first(),
                                pageId = dataStoreManager.pageId.first(),
                                authUser = dataStoreManager.authUser.first(),
                            )
                        persistQuickPicksSnapshot(nativeSelection.sanitizedShelf, accountKey)
                    }
                    Logger.i(
                        "Home",
                        "Loaded continuation: ${list.size} shelves (nativeQuickPicks=${nativeSelection?.sourceTag ?: "none"}, titles=${list.map { it.title }})",
                    )
                    emit(Resource.Success(newContinueParam to list))
                }.onFailure {
                    if (it is CancellationException) throw it
                    emit(Resource.Error<Pair<String?, List<HomeItem>>>(it.message.toString()))
                }
        }.onFailure { error ->
            if (error is CancellationException) throw error
            emit(Resource.Error<Pair<String?, List<HomeItem>>>(error.message.toString()))
        }
    }.flowOn(Dispatchers.IO)

    override fun getNewRelease(
        newReleaseString: String,
        musicVideoString: String,
    ): Flow<Resource<List<HomeItem>>> =
        flow {
            runCatching {
                youTube
                    .newRelease()
                    .onSuccess { result ->
                        emit(Resource.Success<List<HomeItem>>(parseNewRelease(result, newReleaseString, musicVideoString)))
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        emit(Resource.Error<List<HomeItem>>(error.message.toString()))
                    }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                emit(Resource.Error<List<HomeItem>>(error.message.toString()))
            }
        }.flowOn(Dispatchers.IO)

    override fun getChartData(countryCode: String): Flow<Resource<Chart>> =
        flow {
            runCatching {
                youTube
                    .customQuery("FEmusic_charts", country = countryCode)
                    .onSuccess { result ->
                        val data =
                            result.contents
                                ?.singleColumnBrowseResultsRenderer
                                ?.tabs
                                ?.firstOrNull()
                                ?.tabRenderer
                                ?.content
                                ?.sectionListRenderer
                        val chart = parseChart(data)
                        if (chart != null) {
                            emit(Resource.Success<Chart>(chart))
                        } else {
                            emit(Resource.Error<Chart>("Error"))
                        }
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        emit(Resource.Error<Chart>(error.message.toString()))
                    }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                emit(Resource.Error<Chart>(error.message.toString()))
            }
        }.flowOn(Dispatchers.IO)

    override fun getMoodAndMomentsData(): Flow<Resource<Mood>> =
        flow {
            // Serve the cached copy first so the grid paints instantly; the network result is
            // emitted right after and overwrites it. The category list changes about as often as
            // YouTube ships a new mood, so a stale frame costs nothing while a spinner does.
            val cached =
                dataStoreManager.moodAndGenresCache
                    .first()
                    ?.let { runCatching { moodJson.decodeFromString<Mood>(it) }.getOrNull() }
            if (cached != null) {
                emit(Resource.Success<Mood>(cached))
            }
            runCatching {
                ensureYouTubeAuthReady(dataStoreManager, youTube)
                youTube
                    .moodAndGenres()
                    .onSuccess { result ->
                        // Every section is kept, in the order YouTube sent it, under its own
                        // title. Indexing result[0]/result[1] used to break the moment a
                        // signed-in account got an extra "For you" section in front.
                        val sections =
                            result.map { section ->
                                MoodSection(
                                    title = section.title,
                                    items =
                                        section.items.map { item ->
                                            MoodItem(
                                                title = item.title,
                                                params = item.endpoint.params ?: "",
                                                stripeColor = item.stripeColor,
                                            )
                                        },
                                )
                            }
                        val mood = Mood(sections)
                        emit(Resource.Success<Mood>(mood))
                        dataStoreManager.setMoodAndGenresCache(moodJson.encodeToString(mood))
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        // Already showing the cached copy — surfacing an error over it would
                        // replace working content with an error state.
                        if (cached == null) {
                            emit(Resource.Error<Mood>(e.message.toString()))
                        }
                    }
            }.onFailure { e ->
                if (e is CancellationException) throw e
            }
        }.flowOn(Dispatchers.IO)

    override fun getMoodCategoryArtwork(params: String): Flow<String?> =
        flow {
            val cache = readMoodArtworkCache()
            val hit = cache[params]
            if (hit != null && !hit.isStale()) {
                emit(hit.url)
                return@flow
            }
            val resolved =
                youTube
                    .customQuery(
                        browseId = "FEmusic_moods_and_genres_category",
                        params = params,
                    ).getOrNull()
                    ?.let { parseMoodsMomentObject(it) }
                    ?.items
                    ?.firstNotNullOfOrNull { section ->
                        section.contents
                            .firstNotNullOfOrNull { it.thumbnails?.lastOrNull()?.url }
                    }
            emit(resolved)
            if (resolved != null) {
                dataStoreManager.setMoodArtworkCache(
                    moodJson.encodeToString(
                        cache + (params to MoodArtwork(resolved, Clock.System.now().toEpochMilliseconds())),
                    ),
                )
            }
        }.flowOn(Dispatchers.IO)

    private suspend fun readMoodArtworkCache(): Map<String, MoodArtwork> =
        dataStoreManager.moodArtworkCache
            .first()
            ?.let { runCatching { moodJson.decodeFromString<Map<String, MoodArtwork>>(it) }.getOrNull() }
            .orEmpty()

    override fun getMoodData(params: String): Flow<Resource<MoodsMomentObject>> =
        flow {
            runCatching {
                ensureYouTubeAuthReady(dataStoreManager, youTube)
                youTube
                    .customQuery(
                        browseId = "FEmusic_moods_and_genres_category",
                        params = params,
                    ).onSuccess { result ->
                        val data = parseMoodsMomentObject(result)
                        if (data != null) {
                            emit(Resource.Success<MoodsMomentObject>(data))
                        } else {
                            emit(Resource.Error<MoodsMomentObject>("Error"))
                        }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        emit(Resource.Error<MoodsMomentObject>(e.message.toString()))
                    }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                emit(Resource.Error<MoodsMomentObject>(e.message.toString()))
            }
        }.flowOn(Dispatchers.IO)

    override fun getGenreData(params: String): Flow<Resource<GenreObject>> =
        flow {
            runCatching {
                ensureYouTubeAuthReady(dataStoreManager, youTube)
                youTube
                    .customQuery(
                        browseId = "FEmusic_moods_and_genres_category",
                        params = params,
                    ).onSuccess { result ->
                        val data = parseGenreObject(result)
                        if (data != null) {
                            emit(Resource.Success<GenreObject>(data))
                        } else {
                            emit(Resource.Error<GenreObject>("Error"))
                        }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        emit(Resource.Error<GenreObject>(e.message.toString()))
                    }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                emit(Resource.Error<GenreObject>(e.message.toString()))
            }
        }.flowOn(Dispatchers.IO)

    override fun getBrowsePage(
        browseId: String,
        params: String?,
        songString: String,
    ): Flow<Resource<BrowsePage>> =
        flow {
            youTube
                .browse(browseId = browseId, params = params, songString = songString)
                .onSuccess { result ->
                    emit(
                        Resource.Success(
                            BrowsePage(
                                title = result.title,
                                contents =
                                    result.items
                                        .flatMap { it.items }
                                        .distinctBy { it.id }
                                        .map { it.toHomeContent() },
                                moods =
                                    result.items.flatMap { it.moods }.map { item ->
                                        MoodItem(
                                            title = item.title,
                                            params = item.endpoint.params ?: "",
                                            stripeColor = item.stripeColor,
                                        )
                                    },
                            ),
                        ),
                    )
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    emit(Resource.Error<BrowsePage>(e.message.toString()))
                }
        }.flowOn(Dispatchers.IO)
}