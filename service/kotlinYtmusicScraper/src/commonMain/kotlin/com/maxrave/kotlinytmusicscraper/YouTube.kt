package com.maxrave.kotlinytmusicscraper

import com.eygraber.uri.toKmpUri
import com.maxrave.common.ITAG
import com.maxrave.common.NetworkCoordinator
import com.maxrave.domain.utils.MusicVideoType
import com.maxrave.kotlinytmusicscraper.YouTube.Companion.DEFAULT_VISITOR_DATA
import com.maxrave.kotlinytmusicscraper.extension.toListFormat
import com.maxrave.kotlinytmusicscraper.extractor.DirectAudioFastPathParser
import com.maxrave.kotlinytmusicscraper.extractor.DirectAudioFastPathState
import com.maxrave.kotlinytmusicscraper.extractor.ExtractRefusal
import com.maxrave.kotlinytmusicscraper.extractor.ExtractSource
import com.maxrave.kotlinytmusicscraper.extractor.ExtractTiming
import com.maxrave.kotlinytmusicscraper.extractor.ParsedDirectPlayerResponse
import com.maxrave.kotlinytmusicscraper.extractor.StreamHealthRegistry
import com.maxrave.kotlinytmusicscraper.extractor.StreamProbeResult
import com.maxrave.kotlinytmusicscraper.extractor.applyDecodedCiphersToPlayerResponse
import com.maxrave.kotlinytmusicscraper.extractor.contentLengthOf
import com.maxrave.kotlinytmusicscraper.extractor.orderByAudioTrack
import com.maxrave.kotlinytmusicscraper.models.normalizeLoudnessDbToYtMusicScale
import kotlin.math.abs
import com.maxrave.kotlinytmusicscraper.models.AccountInfo
import com.maxrave.kotlinytmusicscraper.models.AlbumItem
import com.maxrave.kotlinytmusicscraper.models.Artist
import com.maxrave.kotlinytmusicscraper.models.ArtistItem
import com.maxrave.kotlinytmusicscraper.models.BrowseEndpoint
import com.maxrave.kotlinytmusicscraper.models.GridRenderer
import com.maxrave.kotlinytmusicscraper.models.MediaType
import com.maxrave.kotlinytmusicscraper.models.MusicCarouselShelfRenderer
import com.maxrave.kotlinytmusicscraper.models.MusicResponsiveListItemRenderer
import com.maxrave.kotlinytmusicscraper.models.MusicShelfRenderer
import com.maxrave.kotlinytmusicscraper.models.MusicTwoRowItemRenderer
import com.maxrave.kotlinytmusicscraper.models.PlaylistItem
import com.maxrave.kotlinytmusicscraper.models.ReturnYouTubeDislikeResponse
import com.maxrave.kotlinytmusicscraper.models.Run
import com.maxrave.kotlinytmusicscraper.models.SearchSuggestions
import com.maxrave.kotlinytmusicscraper.models.SectionListRenderer
import com.maxrave.kotlinytmusicscraper.models.SongInfo
import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.TidalMetadataResult
import com.maxrave.kotlinytmusicscraper.models.VideoItem
import com.maxrave.kotlinytmusicscraper.models.WatchEndpoint
import com.maxrave.kotlinytmusicscraper.models.YTItem
import com.maxrave.kotlinytmusicscraper.models.YTItemType
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.ANDROID
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.IOS
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.IOS_PRODUCER
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.ANDROID_MUSIC
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.TVHTML5
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.TVHTML5_SIMPLY
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.WEB
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.WEB_CREATOR
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.WEB_EMBEDDED
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.WEB_REMIX
import com.maxrave.kotlinytmusicscraper.models.YouTubeLocale
import com.maxrave.kotlinytmusicscraper.models.body.CreatePlaylistBody
import com.maxrave.kotlinytmusicscraper.models.getContinuation
import com.maxrave.kotlinytmusicscraper.models.oddElements
import com.maxrave.kotlinytmusicscraper.models.response.AccountMenuResponse
import com.maxrave.kotlinytmusicscraper.models.response.AccountSwitcherEndpointResponse
import com.maxrave.kotlinytmusicscraper.models.response.AddItemYouTubePlaylistResponse
import com.maxrave.kotlinytmusicscraper.models.response.BrowseResponse
import com.maxrave.kotlinytmusicscraper.models.response.CommentsResponse
import com.maxrave.kotlinytmusicscraper.models.response.CreatePlaylistResponse
import com.maxrave.kotlinytmusicscraper.models.response.ImageUploadResponse
import com.maxrave.kotlinytmusicscraper.models.response.DownloadProgress
import com.maxrave.kotlinytmusicscraper.models.response.GetQueueResponse
import com.maxrave.kotlinytmusicscraper.models.response.GetSearchSuggestionsResponse
import com.maxrave.kotlinytmusicscraper.models.response.LikeStatus
import com.maxrave.kotlinytmusicscraper.models.response.NextAndroidMusicResponse
import com.maxrave.kotlinytmusicscraper.models.response.NextResponse
import com.maxrave.kotlinytmusicscraper.models.response.PipedResponse
import com.maxrave.kotlinytmusicscraper.models.response.PlayerResponse
import com.maxrave.kotlinytmusicscraper.models.response.SearchResponse
import com.maxrave.kotlinytmusicscraper.models.response.SimpMusicChartResponse
import com.maxrave.kotlinytmusicscraper.models.response.TidalSearchResponse
import com.maxrave.kotlinytmusicscraper.models.response.TidalOAuthResponse
import com.maxrave.kotlinytmusicscraper.models.response.RemoteConfig
import com.maxrave.kotlinytmusicscraper.models.response.YouTubeMusicOfficialLyrics
import com.maxrave.kotlinytmusicscraper.models.response.parseAndroidMusicOfficialLyrics
import com.maxrave.kotlinytmusicscraper.models.response.toLikeStatus
import com.maxrave.kotlinytmusicscraper.models.response.toListAccountInfo
import com.maxrave.kotlinytmusicscraper.models.simpmusic.FdroidResponse
import com.maxrave.kotlinytmusicscraper.models.simpmusic.GithubResponse
import com.maxrave.kotlinytmusicscraper.models.sponsorblock.SkipSegments
import com.maxrave.kotlinytmusicscraper.models.youtube.GhostResponse
import com.maxrave.kotlinytmusicscraper.models.youtube.Transcript
import com.maxrave.kotlinytmusicscraper.models.youtube.YouTubeInitialPage
import com.maxrave.kotlinytmusicscraper.models.youtube.tryDecodeText
import com.maxrave.kotlinytmusicscraper.pages.AlbumPage
import com.maxrave.kotlinytmusicscraper.pages.ArtistPage
import com.maxrave.kotlinytmusicscraper.pages.ArtistSection
import com.maxrave.kotlinytmusicscraper.pages.BrowseResult
import com.maxrave.kotlinytmusicscraper.pages.CommentItem
import com.maxrave.kotlinytmusicscraper.pages.CommentsPage
import com.maxrave.kotlinytmusicscraper.pages.CommentsPageParser
import com.maxrave.kotlinytmusicscraper.pages.ExplorePage
import com.maxrave.kotlinytmusicscraper.pages.MoodAndGenres
import com.maxrave.kotlinytmusicscraper.pages.NextPage
import com.maxrave.kotlinytmusicscraper.pages.NextResult
import com.maxrave.kotlinytmusicscraper.pages.PlaylistContinuationPage
import com.maxrave.kotlinytmusicscraper.pages.PlaylistPage
import com.maxrave.kotlinytmusicscraper.pages.RelatedPage
import com.maxrave.kotlinytmusicscraper.pages.SearchPage
import com.maxrave.kotlinytmusicscraper.pages.SearchResult
import com.maxrave.kotlinytmusicscraper.pages.SearchSuggestionPage
import com.maxrave.kotlinytmusicscraper.parser.fromPlaylistContinuationToTrackWithSetVideoId
import com.maxrave.kotlinytmusicscraper.parser.fromPlaylistContinuationToTracks
import com.maxrave.kotlinytmusicscraper.parser.fromPlaylistToTrack
import com.maxrave.kotlinytmusicscraper.parser.fromPlaylistToTrackWithSetVideoId
import com.maxrave.kotlinytmusicscraper.parser.getContinuePlaylistContinuation
import com.maxrave.kotlinytmusicscraper.parser.getPlaylistContinuation
import com.maxrave.kotlinytmusicscraper.parser.getPlaylistExtrasNextContinuation
import com.maxrave.kotlinytmusicscraper.parser.getPlaylistSectionContinuation
import com.maxrave.kotlinytmusicscraper.parser.getRelatedPlaylistItems
import com.maxrave.kotlinytmusicscraper.parser.getReloadParams
import com.maxrave.kotlinytmusicscraper.parser.getSuggestionSongItems
import com.maxrave.kotlinytmusicscraper.parser.hasReloadParams
import com.maxrave.logger.Logger
import com.mohamedrejeb.ksoup.html.parser.KsoupHtmlHandler
import com.mohamedrejeb.ksoup.html.parser.KsoupHtmlParser
import io.ktor.client.call.body
import io.ktor.client.plugins.ResponseException
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.http
import io.ktor.client.statement.bodyAsText
import io.ktor.http.URLBuilder
import io.ktor.http.parseQueryString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.daysUntil
import kotlinx.datetime.toLocalDateTime
import kotlinx.datetime.todayIn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.Path
import kotlin.jvm.JvmInline
import kotlin.math.abs
import kotlin.math.round
import kotlin.coroutines.coroutineContext
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

private const val TAG = "YouTubeScraper"

/** Cap on primary WEB_REMIX Innertube player request so fallbacks start inside the resolver budget. */
private const val PLAYER_REQUEST_TIMEOUT_MS = 6_000L

/** Cap on fallback ANDROID/TVHTML5 player requests after WEB_REMIX fails or times out. */
private const val FALLBACK_PLAYER_REQUEST_TIMEOUT_MS = 5_000L

/** Cap on OMV -> ATV official audio lookup so poor networks still resolve studio tracks reliably. */
private const val AUDIO_VARIANT_RESOLVE_TIMEOUT_MS = 5_000L

/** Sub-budget for the `next` counterpart step so a slow `next` never starves `FILTER_SONG` search. */
private const val AUDIO_VARIANT_NEXT_TIMEOUT_MS = 2_200L

/** Cap on the anonymous VISIONOS direct audio POST before yielding to BravePipe. */
private const val VISIONOS_FAST_PATH_TIMEOUT_MS = 4_500L

/** Delay before starting BravePipe while VISIONOS races in parallel (or 0ms on early failure). */
private const val VISIONOS_BRAVE_HEDGE_DELAY_MS = 700L

/** Brief wait for WEB_REMIX confirmation when VISIONOS reports definitive content unavailability. */
private const val DEFINITIVE_WEB_REMIX_WAIT_MS = 1_500L

/** Total wall-clock budget for serial direct client fallback requests under poor connectivity. */
private const val DIRECT_FALLBACK_BUDGET_MS = 16_000L

/** Overall cap on BravePipe/PipePipe fallback extraction so slow networks never stall for minutes. */
private const val EXTRACTOR_OVERALL_TIMEOUT_MS = 10_000L

/** Reuse anonymous VISIONOS visitorData (fetched without session cookies) for up to 30 minutes. */
private const val VISIONOS_VISITOR_DATA_TTL_MS = 30 * 60 * 1000L

private const val ALBUM_ATV_CACHE_MAX_SIZE = 200
private const val ALBUM_ATV_CACHE_TTL_MS = 6 * 60 * 60 * 1000L

/**
 * Typed outcome of an `OMV -> ATV` official studio audio lookup so callers distinguish between a
 * confirmed absence ([NotFound]) and a transient network/timeout error ([TransientFailure]).
 */
sealed interface AudioVariantResolution {
    data class Found(
        val videoId: String,
    ) : AudioVariantResolution

    data object NotFound : AudioVariantResolution

    data class TransientFailure(
        val reason: String,
    ) : AudioVariantResolution
}

/**
 * Special thanks to [z-huang/InnerTune](https://github.com/z-huang/InnerTune)
 * This library is from [z-huang/InnerTune] and I just modified it to comply with SimpMusic
 *
 * Here is the object that can create all request to YouTube Music and Spotify in SimpMusic
 * Using YouTube Internal API
 * @author maxrave-dev
 */

class YouTube {
    private val ytMusic = Ytmusic()
    private val directTempRejectedIds = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
    private val directAudioFastPath = DirectAudioFastPathState()
    private val directFallbackClientHealth = com.maxrave.kotlinytmusicscraper.extractor.DirectFallbackClientHealth()
    private val inFlightAlbumAtvUpgrades = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
    private val visionOsVisitorMutex = Mutex()
    private val warmUpScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val extractorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var cachedVisionOsVisitorData: String? = null
    private var cachedVisionOsVisitorDataAtMs: Long = 0L

    private val tidalTokenMutex = Mutex()
    private var tidalAccessToken: String? = null
    private var tidalTokenExpiresAt: Long = 0L

    var cookiePath: Path?
        get() = ytMusic.cookiePath
        set(value) {
            ytMusic.cookiePath = value
        }

    /**
     * Set the locale and language for YouTube Music
     */
    var locale: YouTubeLocale
        get() = ytMusic.locale
        set(value) {
            ytMusic.locale = value
        }

    /**
     * Set custom visitorData for client (default is @see [DEFAULT_VISITOR_DATA])
     */
    var visitorData: String?
        get() = ytMusic.visitorData
        set(value) {
            ytMusic.visitorData = value
        }

    var dataSyncId: String?
        get() = ytMusic.dataSyncId
        set(value) {
            ytMusic.dataSyncId = value
        }

    /**
     * Set cookie and authentication header for client (for log in option)
     */
    var cookie: String?
        get() = ytMusic.cookie
        set(value) {
            ytMusic.cookie = value
        }

    var pageId: String?
        get() = ytMusic.pageId
        set(value) {
            ytMusic.pageId = value
        }

    var authUser: Int
        get() = ytMusic.authUser
        set(value) {
            ytMusic.authUser = value
        }

    /**
     * TIDAL credentials, backed by [Ytmusic]. Set by the data layer from cached remote config.
     */
    var tidalClientId: String
        get() = ytMusic.tidalClientId
        set(value) {
            ytMusic.tidalClientId = value
        }

    var tidalClientSecret: String
        get() = ytMusic.tidalClientSecret
        set(value) {
            ytMusic.tidalClientSecret = value
        }

    /**
     * Json deserializer for PO token request
     */
    private val poTokenJsonDeserializer =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            coerceInputValues = true
            useArrayPolymorphism = true
        }

    private fun String.getPoToken(): String? =
        this
            .replace("[", "")
            .replace("]", "")
            .split(",")
            .findLast { it.contains("\"") }
            ?.replace("\"", "")

    /**
     * Remove proxy for client
     */
    fun removeProxy() {
        ytMusic.proxy = null
    }

    /**
     * Set the proxy for client
     */
    fun setProxy(
        isHttp: Boolean,
        host: String,
        port: Int,
    ) {
        runCatching {
            if (isHttp) ProxyBuilder.http("$host:$port") else ProxyBuilder.socks(host, port)
        }.onSuccess {
            ytMusic.proxy = it
        }.onFailure {
            it.printStackTrace()
        }
    }

    private val listPipedInstances =
        listOf(
            "https://pipedapi.nosebs.ru",
            "https://pipedapi.kavin.rocks",
            "https://pipedapi.tokhmi.xyz",
            "https://pipedapi.syncpundit.io",
            "https://pipedapi.leptons.xyz",
            "https://pipedapi.r4fo.com",
            "https://yapi.vyper.me",
            "https://pipedapi-libre.kavin.rocks",
        )

    /**
     * Search for a song, album, artist, playlist, etc.
     * @param query the search query
     * @param filter the search filter (see in [SearchFilter])
     * @return a [Result]<[SearchResult]> object
     */
    suspend fun search(
        query: String,
        filter: SearchFilter,
    ): Result<SearchResult> =
        runCatching {
            val response = ytMusic.search(WEB_REMIX, query, filter.value).body<SearchResponse>()
            SearchPage.parseSearchResponse(response)
        }

    /**
     * Every search request response a limited data. Use this function to get the next data
     * @param continuation continuation token from [SearchResult.continuation]
     * @return a [Result]<[SearchResult]> object
     */
    suspend fun searchContinuation(continuation: String): Result<SearchResult> =
        runCatching {
            val response = ytMusic.search(WEB_REMIX, continuation = continuation).body<SearchResponse>()
            SearchPage.parseSearchContinuation(response)
        }

    /**
     * Get the album page data from YouTube Music
     * @param browseId the album browseId
     * @param withSongs if true, the function will get the songs data too
     * @return a [Result]<[AlbumPage]> object
     */
    suspend fun album(
        browseId: String,
        withSongs: Boolean = true,
    ): Result<AlbumPage> =
        runCatching {
            val response =
                runCatching {
                    ytMusic.browse(WEB_REMIX, browseId, noLogin = true).body<BrowseResponse>()
                }.getOrNull()?.takeIf { it.contents != null }
                    ?: ytMusic.browse(WEB_REMIX, browseId).body<BrowseResponse>()
            val playlistId =
                response.microformat
                    ?.microformatDataRenderer
                    ?.urlCanonical
                    ?.substringAfterLast('=')!!
            val albumItem =
                AlbumItem(
                    browseId = browseId,
                    playlistId = playlistId,
                    title =
                        response.contents
                            ?.twoColumnBrowseResultsRenderer
                            ?.tabs
                            ?.firstOrNull()
                            ?.tabRenderer
                            ?.content
                            ?.sectionListRenderer
                            ?.contents
                            ?.firstOrNull()
                            ?.musicResponsiveHeaderRenderer
                            ?.title
                            ?.runs
                            ?.firstOrNull()
                            ?.text ?: "",
                    artists =
                        response.contents
                            ?.twoColumnBrowseResultsRenderer
                            ?.tabs
                            ?.firstOrNull()
                            ?.tabRenderer
                            ?.content
                            ?.sectionListRenderer
                            ?.contents
                            ?.firstOrNull()
                            ?.musicResponsiveHeaderRenderer
                            ?.straplineTextOne
                            ?.runs
                            ?.oddElements()
                            ?.map {
                                Artist(
                                    name = it.text,
                                    id = it.navigationEndpoint?.browseEndpoint?.browseId,
                                )
                            }!!,
                    year =
                        response.contents.twoColumnBrowseResultsRenderer.tabs
                            .firstOrNull()
                            ?.tabRenderer
                            ?.content
                            ?.sectionListRenderer
                            ?.contents
                            ?.firstOrNull()
                            ?.musicResponsiveHeaderRenderer
                            ?.subtitle
                            ?.runs
                            ?.lastOrNull()
                            ?.text
                            ?.toIntOrNull(),
                    thumbnail =
                        response.contents.twoColumnBrowseResultsRenderer.tabs
                            .firstOrNull()
                            ?.tabRenderer
                            ?.content
                            ?.sectionListRenderer
                            ?.contents
                            ?.firstOrNull()
                            ?.musicResponsiveHeaderRenderer
                            ?.thumbnail
                            ?.musicThumbnailRenderer
                            ?.getThumbnailUrl()!!,
                )
            val parsedSongs =
                if (withSongs) {
                    val rawSongs =
                        albumSongs(
                            response.contents
                                .twoColumnBrowseResultsRenderer
                                .secondaryContents
                                ?.sectionListRenderer
                                ?.contents
                                ?.firstOrNull()
                                ?.musicShelfRenderer
                                ?.contents,
                            albumItem,
                        ).getOrThrow()
                    val nowMs = Clock.System.now().toEpochMilliseconds()
                    val afterCache = applyCachedAlbumAtvUpgrades(rawSongs, nowMs)
                    if (afterCache.any { MusicVideoType.isVideoSong(it.musicVideoType) }) {
                        var shouldLaunch = false
                        inFlightAlbumAtvUpgrades.update { current ->
                            if (browseId in current) {
                                current
                            } else {
                                shouldLaunch = true
                                current + browseId
                            }
                        }
                        if (shouldLaunch) {
                            warmUpScope.launch {
                                try {
                                    resolveAlbumVideoSongs(playlistId, afterCache)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                } finally {
                                    inFlightAlbumAtvUpgrades.update { it - browseId }
                                }
                            }
                        }
                    }
                    afterCache
                } else {
                    emptyList()
                }
            val secondarySection =
                response.contents
                    .twoColumnBrowseResultsRenderer
                    .secondaryContents
                    ?.sectionListRenderer
            val collectedCarousels =
                secondarySection
                    ?.contents
                    ?.mapNotNull { it.musicCarouselShelfRenderer }
                    ?.toMutableList()
                    ?: mutableListOf()
            val secondaryContinuation =
                secondarySection?.continuations?.getContinuation()
                    ?: secondarySection
                        ?.contents
                        ?.lastOrNull()
                        ?.continuationItemRenderer
                        ?.continuationEndpoint
                        ?.continuationCommand
                        ?.token
            if (secondaryContinuation != null && collectedCarousels.size < 2) {
                runCatching {
                    val contResponse =
                        ytMusic
                            .browse(
                                client = WEB_REMIX,
                                continuation = secondaryContinuation,
                            ).body<BrowseResponse>()
                    contResponse.continuationContents
                        ?.sectionListContinuation
                        ?.contents
                        ?.mapNotNull { it.musicCarouselShelfRenderer }
                        ?.let { collectedCarousels.addAll(it) }
                    contResponse.onResponseReceivedActions
                        ?.flatMap { it.appendContinuationItemsAction?.continuationItems.orEmpty() }
                        ?.mapNotNull { it.musicCarouselShelfRenderer }
                        ?.let { collectedCarousels.addAll(it) }
                }
            }
            val (otherVersions, similarAlbums) =
                AlbumPage.classifySecondaryCarousels(
                    currentBrowseId = browseId,
                    albumTitle = albumItem.title,
                    carousels = collectedCarousels,
                )
            AlbumPage(
                album = albumItem,
                songs = parsedSongs,
                description =
                    getDescription(
                        response.contents.twoColumnBrowseResultsRenderer.tabs
                            .firstOrNull()
                            ?.tabRenderer
                            ?.content
                            ?.sectionListRenderer
                            ?.contents
                            ?.firstOrNull()
                            ?.musicResponsiveHeaderRenderer
                            ?.description
                            ?.musicDescriptionShelfRenderer
                            ?.description
                            ?.runs,
                    ),
                duration =
                    response.contents.twoColumnBrowseResultsRenderer.tabs
                        .firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.firstOrNull()
                        ?.musicResponsiveHeaderRenderer
                        ?.secondSubtitle
                        ?.runs
                        ?.get(2)
                        ?.text ?: "",
                thumbnails =
                    response.contents.twoColumnBrowseResultsRenderer.tabs
                        .firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.firstOrNull()
                        ?.musicResponsiveHeaderRenderer
                        ?.thumbnail
                        ?.musicThumbnailRenderer
                        ?.thumbnail,
                otherVersion = otherVersions,
                similarAlbums = similarAlbums,
            )
        }

    /**
     * Joins every run of a description. A link run contributes its `urlEndpoint` URL rather than
     * its text, which YouTube shortens for display (`…/wiki/Ariana_...`) — the description view
     * makes URLs clickable, and the shortened form would open the wrong page.
     */
    private fun getDescription(runs: List<Run>?): String {
        var description = ""
        if (!runs.isNullOrEmpty()) {
            for (run in runs) {
                description += run.navigationEndpoint?.urlEndpoint?.url ?: run.text
            }
        }
        Logger.d("description", description)
        return description
    }

    private fun albumSongs(
        content: List<MusicShelfRenderer.Content>?,
        album: AlbumItem,
    ): Result<List<SongItem>> =
        runCatching {
            if (content == null) {
                return@runCatching emptyList()
            } else {
                return@runCatching content.mapNotNull {
                    AlbumPage.fromMusicResponsiveListItemRenderer(it.musicResponsiveListItemRenderer, album)
                }
            }
        }

    private data class CachedAtvUpgrade(
        val audioId: String,
        val duration: Int?,
        val musicVideoType: String,
        val expiresAtMs: Long,
    )

    private val albumAtvCache = MutableStateFlow<Map<String, CachedAtvUpgrade>>(emptyMap())

    @OptIn(ExperimentalTime::class)
    private fun getCachedAlbumAtvUpgrade(
        videoId: String,
        nowMs: Long,
    ): CachedAtvUpgrade? = albumAtvCache.value[videoId]?.takeIf { nowMs < it.expiresAtMs }

    @OptIn(ExperimentalTime::class)
    private fun recordAlbumAtvUpgrade(
        originalVideoId: String,
        resolvedAudio: SongItem,
        nowMs: Long,
    ) {
        val entry =
            CachedAtvUpgrade(
                audioId = resolvedAudio.id,
                duration = resolvedAudio.duration,
                musicVideoType = resolvedAudio.musicVideoType ?: "MUSIC_VIDEO_TYPE_ATV",
                expiresAtMs = nowMs + ALBUM_ATV_CACHE_TTL_MS,
            )
        albumAtvCache.update { current ->
            val updated = current.filterValues { nowMs < it.expiresAtMs }.toMutableMap()
            updated.remove(originalVideoId)
            updated[originalVideoId] = entry
            while (updated.size > ALBUM_ATV_CACHE_MAX_SIZE) {
                val eldest = updated.keys.firstOrNull() ?: break
                updated.remove(eldest)
            }
            updated
        }
    }

    private fun applyCachedAlbumAtvUpgrades(
        songs: List<SongItem>,
        nowMs: Long,
    ): List<SongItem> =
        songs.map { song ->
            if (!MusicVideoType.isVideoSong(song.musicVideoType)) {
                song
            } else {
                val cached = getCachedAlbumAtvUpgrade(song.id, nowMs)
                if (cached != null) {
                    song.copy(
                        id = cached.audioId,
                        duration = cached.duration ?: song.duration,
                        musicVideoType = cached.musicVideoType,
                    )
                } else {
                    song
                }
            }
        }

    @OptIn(ExperimentalTime::class)
    private suspend fun resolveAlbumVideoSongs(
        playlistId: String,
        songs: List<SongItem>,
    ): List<SongItem> {
        if (songs.none { MusicVideoType.isVideoSong(it.musicVideoType) }) return songs
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val afterCache = applyCachedAlbumAtvUpgrades(songs, nowMs)
        if (afterCache.none { MusicVideoType.isVideoSong(it.musicVideoType) }) return afterCache

        val nextItems =
            withTimeoutOrNull(2_500L) {
                runCatching {
                    next(WatchEndpoint(playlistId = playlistId), noLogin = true).getOrNull()?.items.orEmpty()
                }.getOrDefault(emptyList())
            }.orEmpty()
        val afterNext =
            if (nextItems.isEmpty()) {
                afterCache
            } else {
                afterCache.map { song ->
                    if (!MusicVideoType.isVideoSong(song.musicVideoType)) {
                        return@map song
                    }
                    val resolvedAudio =
                        nextItems
                            .firstOrNull { it.id == song.id }
                            ?.counterpart
                            ?.takeIf { MusicVideoType.isAudio(it.musicVideoType) }
                            ?: nextItems.firstOrNull { candidate ->
                                MusicVideoType.isAudio(candidate.musicVideoType) &&
                                    AudioVariantMatcher.isAudioCandidateMatch(
                                        candidate = candidate,
                                        expectedTitle = song.title,
                                        expectedArtist = song.artists.firstOrNull()?.name,
                                        expectedDurationSec = song.duration,
                                        excludeVideoId = song.id,
                                    )
                            }
                    if (resolvedAudio != null) {
                        recordAlbumAtvUpgrade(song.id, resolvedAudio, nowMs)
                        Logger.i(
                            TAG,
                            "Album track upgraded to ATV audio: ${song.title} (${song.id} ${song.musicVideoType} -> ${resolvedAudio.id} ${resolvedAudio.musicVideoType})",
                        )
                        song.copy(
                            id = resolvedAudio.id,
                            duration = resolvedAudio.duration ?: song.duration,
                            musicVideoType = resolvedAudio.musicVideoType ?: "MUSIC_VIDEO_TYPE_ATV",
                        )
                    } else {
                        song
                    }
                }
            }
        val unresolvedVideoIndices =
            afterNext.indices
                .filter { MusicVideoType.isVideoSong(afterNext[it].musicVideoType) }
                .take(3)
        if (unresolvedVideoIndices.isEmpty()) return afterNext

        val searchReplacements =
            withTimeoutOrNull(2_000L) {
                coroutineScope {
                    unresolvedVideoIndices
                        .map { idx ->
                            val song = afterNext[idx]
                            async {
                                val cleanedTitle =
                                    AudioVariantMatcher.cleanTrackTitleForAudioSearch(song.title)
                                        ?: return@async null
                                val artistName = song.artists.firstOrNull()?.name?.trim().orEmpty()
                                val query = "$cleanedTitle $artistName".trim()
                                val candidates =
                                    try {
                                        search(query, SearchFilter.FILTER_SONG)
                                            .getOrNull()
                                            ?.items
                                            .orEmpty()
                                            .filterIsInstance<SongItem>()
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        emptyList()
                                    }
                                val best =
                                    AudioVariantMatcher.pickBestAudioCandidate(
                                        candidates = candidates,
                                        expectedTitle = cleanedTitle,
                                        expectedArtist = artistName.ifBlank { null },
                                        expectedDurationSec = song.duration,
                                        excludeVideoId = song.id,
                                    )
                                best?.let { idx to it }
                            }
                        }.awaitAll()
                        .filterNotNull()
                        .toMap()
                }
            }.orEmpty()
        if (searchReplacements.isEmpty()) return afterNext
        val searchNowMs = Clock.System.now().toEpochMilliseconds()
        return afterNext.mapIndexed { idx, song ->
            val resolvedAudio = searchReplacements[idx] ?: return@mapIndexed song
            recordAlbumAtvUpgrade(song.id, resolvedAudio, searchNowMs)
            Logger.i(
                TAG,
                "Album track upgraded to ATV audio (search): ${song.title} (${song.id} ${song.musicVideoType} -> ${resolvedAudio.id} ${resolvedAudio.musicVideoType})",
            )
            song.copy(
                id = resolvedAudio.id,
                duration = resolvedAudio.duration ?: song.duration,
                musicVideoType = resolvedAudio.musicVideoType ?: "MUSIC_VIDEO_TYPE_ATV",
            )
        }
    }

    /**
     * Resolves an official `MUSIC_VIDEO_TYPE_ATV` audio track ID for [videoId] (e.g. an `OMV` music
     * video whose audio stream carries an intro silence or credit roll). Returns null if no closely
     * matching official studio track exists or the lookup fails transiently.
     */
    suspend fun resolveOfficialAudioVariantId(
        videoId: String,
        title: String?,
        artist: String?,
        expectedDurationSec: Int? = null,
    ): String? =
        (resolveOfficialAudioVariantResult(videoId, title, artist, expectedDurationSec) as? AudioVariantResolution.Found)?.videoId

    /**
     * Typed version of [resolveOfficialAudioVariantId] that distinguishes confirmed absence
     * ([AudioVariantResolution.NotFound]) from transient network/timeout failures
     * ([AudioVariantResolution.TransientFailure]) so transient 4G stalls never poison the negative cache.
     */
    suspend fun resolveOfficialAudioVariantResult(
        videoId: String,
        title: String?,
        artist: String?,
        expectedDurationSec: Int? = null,
    ): AudioVariantResolution =
        withTimeoutOrNull(AUDIO_VARIANT_RESOLVE_TIMEOUT_MS) {
            var nextCompletedCleanly = false
            val nextResult =
                withTimeoutOrNull(AUDIO_VARIANT_NEXT_TIMEOUT_MS) {
                    try {
                        val res = next(WatchEndpoint(videoId = videoId), noLogin = true)
                        if (res.isSuccess) {
                            nextCompletedCleanly = true
                            res.getOrNull()?.items.orEmpty()
                        } else {
                            null
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
            nextResult
                ?.firstOrNull { it.id == videoId }
                ?.counterpart
                ?.takeIf { counterpart ->
                    counterpart.id != videoId &&
                        MusicVideoType.isAudio(counterpart.musicVideoType) &&
                        AudioVariantMatcher.isDurationClose(counterpart.duration, expectedDurationSec)
                }?.let { return@withTimeoutOrNull AudioVariantResolution.Found(it.id) }

            val cleanedTitle = AudioVariantMatcher.cleanTrackTitleForAudioSearch(title)
            if (cleanedTitle == null) {
                return@withTimeoutOrNull if (nextCompletedCleanly) {
                    AudioVariantResolution.NotFound
                } else {
                    AudioVariantResolution.TransientFailure("next_failed_no_title")
                }
            }
            val cleanedArtist = artist?.trim().orEmpty()
            val query = "$cleanedTitle $cleanedArtist".trim()
            val searchResult =
                try {
                    search(query, SearchFilter.FILTER_SONG)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withTimeoutOrNull AudioVariantResolution.TransientFailure(e.message ?: "search_exception")
                }
            if (searchResult.isFailure) {
                return@withTimeoutOrNull AudioVariantResolution.TransientFailure(
                    searchResult.exceptionOrNull()?.message ?: "search_failed",
                )
            }
            val candidates = searchResult.getOrNull()?.items.orEmpty().filterIsInstance<SongItem>()
            val best =
                AudioVariantMatcher.pickBestAudioCandidate(
                    candidates = candidates,
                    expectedTitle = cleanedTitle,
                    expectedArtist = cleanedArtist.ifBlank { null },
                    expectedDurationSec = expectedDurationSec,
                    excludeVideoId = videoId,
                )
            if (best != null) {
                AudioVariantResolution.Found(best.id)
            } else {
                AudioVariantResolution.NotFound
            }
        } ?: AudioVariantResolution.TransientFailure("timeout")

    private val videoCounterpartCacheLock = Mutex()
    private val videoCounterpartCache = LinkedHashMap<String, String?>(64)

    /**
     * Resolves the paired official music video (`OMV`) counterpart ID for an audio track using:
     * 1. YouTube Music's `next` response (`playlistPanelVideoWrapperRenderer.counterpart`) when present;
     * 2. Fallback to YouTube Music `FILTER_VIDEO` search matched strictly by title, artist, and duration
     *    (required for non-Premium / anonymous sessions where `next` strips counterpart wrappers).
     * Cached in memory (LRU 64 entries) so repeated opens/toggles do not hit the network.
     */
    suspend fun fetchVideoCounterpartId(
        videoId: String,
        title: String? = null,
        artist: String? = null,
        durationSec: Int? = null,
    ): Result<String?> =
        runCatching {
            if (videoId.isBlank()) return@runCatching null
            videoCounterpartCacheLock.withLock {
                if (videoCounterpartCache.containsKey(videoId)) {
                    return@runCatching videoCounterpartCache[videoId]
                }
            }
            var completedCleanly = false
            val nextResult =
                withTimeoutOrNull(3_000L) {
                    val res = next(WatchEndpoint(videoId = videoId))
                    if (res.isSuccess) completedCleanly = true
                    res.getOrNull()
                }
            var counterpartId =
                nextResult?.items
                    ?.firstOrNull { it.id == videoId }
                    ?.counterpart
                    ?.takeIf { counterpart ->
                        counterpart.id != videoId &&
                            MusicVideoType.isVideoSong(counterpart.musicVideoType)
                    }?.id
            var resolvedVia = if (counterpartId != null) "next" else "none"

            if (counterpartId == null && !title.isNullOrBlank()) {
                val cleanedTitle = AudioVariantMatcher.cleanTrackTitleForAudioSearch(title) ?: title.trim()
                val cleanedArtist = artist?.trim().orEmpty()
                val query = "$cleanedTitle $cleanedArtist".trim()
                if (query.isNotBlank()) {
                    val searchRes =
                        withTimeoutOrNull(4_000L) {
                            search(query, SearchFilter.FILTER_VIDEO)
                        }
                    if (searchRes?.isSuccess == true) {
                        completedCleanly = true
                        val candidates =
                            searchRes
                                .getOrNull()
                                ?.items
                                .orEmpty()
                                .filterIsInstance<VideoItem>()
                        counterpartId =
                            VideoCounterpartMatcher.pickBestVideoCandidate(
                                candidates = candidates,
                                expectedTitle = cleanedTitle,
                                expectedArtist = cleanedArtist.ifBlank { null },
                                expectedDurationSec = durationSec,
                                excludeVideoId = videoId,
                            )?.id
                        if (counterpartId != null) {
                            resolvedVia = "search_video"
                        }
                    }
                }
            }

            if (counterpartId != null || completedCleanly) {
                videoCounterpartCacheLock.withLock {
                    if (videoCounterpartCache.size >= 64) {
                        videoCounterpartCache.keys.firstOrNull()?.let(videoCounterpartCache::remove)
                    }
                    videoCounterpartCache[videoId] = counterpartId
                }
            }
            Logger.d("VideoMode", "Counterpart for $videoId -> $counterpartId (via=$resolvedVia)")
            counterpartId
        }

    internal object VideoCounterpartMatcher {
        private val TRAILING_TAG_REGEX =
            Regex("""\s*[\(\[][^)\]]*[\)\]]\s*""")
        private val NON_ALNUM_REGEX = Regex("[^\\p{L}\\p{N}]+")
        private val REJECT_KEYWORDS =
            listOf(
                "karaoke",
                "instrumental",
                "cover",
                "reaction",
                "tutorial",
                "lesson",
                "piano version",
                "guitar cover",
                "slowed",
                "sped up",
                "nightcore",
                "8d audio",
                "1 hour",
                "10 hours",
                "shorts",
            )

        private fun normalize(s: String): String =
            NON_ALNUM_REGEX
                .replace(s.lowercase(), " ")
                .trim()

        private fun compact(s: String): String =
            NON_ALNUM_REGEX.replace(s.lowercase(), "")

        fun pickBestVideoCandidate(
            candidates: List<VideoItem>,
            expectedTitle: String,
            expectedArtist: String?,
            expectedDurationSec: Int?,
            excludeVideoId: String,
        ): VideoItem? {
            val expTitleNorm = normalize(expectedTitle.replace(TRAILING_TAG_REGEX, " "))
            if (expTitleNorm.isEmpty()) return null
            val expArtistNorm = expectedArtist?.let(::normalize).orEmpty()
            val expArtistCompact = expectedArtist?.let(::compact).orEmpty()
            val expTitleLower = expectedTitle.lowercase()
            val expectedIsLive = expTitleLower.contains("live") || expTitleLower.contains("ao vivo")
            val expectedIsRemix = expTitleLower.contains("remix")

            var best: VideoItem? = null
            var bestScore = Int.MIN_VALUE

            for (cand in candidates) {
                if (cand.id.isBlank() || cand.id == excludeVideoId || cand.isLive) continue
                val rawTitleLower = cand.title.lowercase()
                if (REJECT_KEYWORDS.any { kw -> kw in rawTitleLower && kw !in expTitleLower }) continue
                if (!expectedIsRemix && "remix" in rawTitleLower) continue

                val dur = cand.duration
                if (expectedDurationSec != null && expectedDurationSec > 0 && dur != null && dur > 0) {
                    val minDur = (expectedDurationSec - 60).coerceAtLeast(30)
                    val maxDur = expectedDurationSec + 180
                    if (dur !in minDur..maxDur) continue
                }

                // Strip leading "Artist - " if YouTube video title includes artist prefix.
                val strippedTags = cand.title.replace(TRAILING_TAG_REGEX, " ").trim()
                val titlePart =
                    if (" - " in strippedTags) {
                        strippedTags.substringAfter(" - ").trim()
                    } else {
                        strippedTags
                    }
                val candTitleNorm = normalize(titlePart)
                val fullCandNorm = normalize(strippedTags)
                val titleMatch =
                    candTitleNorm == expTitleNorm ||
                        fullCandNorm == expTitleNorm ||
                        candTitleNorm.startsWith("$expTitleNorm ") ||
                        expTitleNorm.startsWith("$candTitleNorm ") ||
                        fullCandNorm.contains(expTitleNorm)
                if (!titleMatch) continue

                if (expArtistNorm.isNotEmpty()) {
                    val artistInList =
                        cand.artists.any { art ->
                            val n = normalize(art.name.removeSuffix("VEVO").removeSuffix("vevo"))
                            val c = compact(art.name.removeSuffix("VEVO").removeSuffix("vevo"))
                            (n.isNotEmpty() && (n == expArtistNorm || n.contains(expArtistNorm) || expArtistNorm.contains(n))) ||
                                (c.isNotEmpty() && expArtistCompact.isNotEmpty() && (c == expArtistCompact || c.contains(expArtistCompact) || expArtistCompact.contains(c)))
                        }
                    val artistInTitle =
                        fullCandNorm.contains(expArtistNorm) ||
                            (expArtistCompact.length >= 4 && compact(cand.title).contains(expArtistCompact))
                    if (!artistInList && !artistInTitle) continue
                }

                var score = 0
                if (cand.musicVideoType == "MUSIC_VIDEO_TYPE_OMV") score += 40
                if ("official music video" in rawTitleLower || "videoclipe oficial" in rawTitleLower || "clipe oficial" in rawTitleLower) {
                    score += 30
                } else if ("official video" in rawTitleLower || "music video" in rawTitleLower) {
                    score += 20
                }
                if (cand.artists.any { it.name.contains("vevo", ignoreCase = true) }) score += 15
                if (candTitleNorm == expTitleNorm) score += 10
                if ("lyric" in rawTitleLower || "letra" in rawTitleLower || "official audio" in rawTitleLower || "audio only" in rawTitleLower) {
                    score -= 30
                }
                if (!expectedIsLive && ("live" in rawTitleLower || "ao vivo" in rawTitleLower)) {
                    score -= 20
                }
                if (expectedDurationSec != null && expectedDurationSec > 0 && dur != null && dur > 0) {
                    score -= (abs(dur - expectedDurationSec) / 10).coerceAtMost(20)
                }

                if (score > bestScore) {
                    bestScore = score
                    best = cand
                }
            }
            return best
        }
    }

    internal object AudioVariantMatcher {
        private val VIDEO_SUFFIX_REGEX =
            Regex(
                """\s*[\(\[][^)\]]*(official\s*(music\s*)?video|music\s*video|lyric\s*video|official\s*audio|video\s*clip|videoclipe|clip\s*oficial|hd|4k|mv)[^)\]]*[\)\]]\s*$""",
                RegexOption.IGNORE_CASE,
            )
        private val NON_ALNUM_REGEX = Regex("[^\\p{L}\\p{N}]+")

        fun cleanTrackTitleForAudioSearch(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            var cleaned = raw.trim()
            while (true) {
                val stripped = VIDEO_SUFFIX_REGEX.replace(cleaned, "").trim()
                if (stripped == cleaned || stripped.isEmpty()) break
                cleaned = stripped
            }
            return cleaned.takeIf { it.isNotBlank() }
        }

        fun normalizeCompare(text: String?): String =
            text.orEmpty()
                .lowercase()
                .replace(NON_ALNUM_REGEX, " ")
                .trim()

        fun isDurationClose(
            candidateSec: Int?,
            expectedSec: Int?,
        ): Boolean {
            if (expectedSec == null || expectedSec <= 0 || candidateSec == null || candidateSec <= 0) {
                return true
            }
            val tolerance = maxOf(4, (expectedSec * 0.03).toInt())
            return abs(candidateSec - expectedSec) <= tolerance
        }

        fun isAudioCandidateMatch(
            candidate: SongItem,
            expectedTitle: String,
            expectedArtist: String?,
            expectedDurationSec: Int?,
            excludeVideoId: String,
        ): Boolean {
            if (candidate.id == excludeVideoId) return false
            if (!MusicVideoType.isAudio(candidate.musicVideoType)) return false
            val candTitle = normalizeCompare(cleanTrackTitleForAudioSearch(candidate.title) ?: candidate.title)
            val expTitle = normalizeCompare(cleanTrackTitleForAudioSearch(expectedTitle) ?: expectedTitle)
            if (candTitle.isEmpty() || expTitle.isEmpty()) return false
            val titleMatches =
                candTitle == expTitle ||
                    (candTitle.startsWith("$expTitle ") && !candTitle.contains("remix") && !candTitle.contains("slowed") && !candTitle.contains("live")) ||
                    (expTitle.startsWith("$candTitle ") && !expTitle.contains("remix") && !expTitle.contains("slowed") && !expTitle.contains("live"))
            if (!titleMatches) return false
            if (!expectedArtist.isNullOrBlank()) {
                val expArtistNorm = normalizeCompare(expectedArtist)
                val artistMatches =
                    candidate.artists.any { art ->
                        val candArtNorm = normalizeCompare(art.name)
                        candArtNorm.isNotEmpty() &&
                            (candArtNorm == expArtistNorm || candArtNorm.contains(expArtistNorm) || expArtistNorm.contains(candArtNorm))
                    }
                if (!artistMatches) return false
            }
            return isDurationClose(candidate.duration, expectedDurationSec)
        }

        fun pickBestAudioCandidate(
            candidates: List<SongItem>,
            expectedTitle: String,
            expectedArtist: String?,
            expectedDurationSec: Int?,
            excludeVideoId: String,
        ): SongItem? {
            val matching =
                candidates.filter {
                    isAudioCandidateMatch(it, expectedTitle, expectedArtist, expectedDurationSec, excludeVideoId)
                }
            if (matching.isEmpty()) return null
            if (expectedDurationSec == null || expectedDurationSec <= 0) return matching.first()
            return matching.minByOrNull { cand ->
                cand.duration?.let { abs(it - expectedDurationSec) } ?: Int.MAX_VALUE
            }
        }
    }

    suspend fun testArtist(browseId: String): Result<ArrayList<ArtistSection>> =
        runCatching {
            val response = ytMusic.browse(WEB_REMIX, browseId).body<BrowseResponse>()
            val artistSections = arrayListOf<ArtistSection>()
            val content =
                response.contents
                    ?.singleColumnBrowseResultsRenderer
                    ?.tabs
                    ?.firstOrNull()
                    ?.tabRenderer
                    ?.content
                    ?.sectionListRenderer
                    ?.contents
            if (content != null) {
                for (i in 0 until content.size) {
                    ArtistPage
                        .fromSectionListRendererContent(content.get(i))
                        ?.let { artistSections.add(it) }
                    Logger.d(TAG, "Section $i checking \n artistSection ${artistSections.lastOrNull()}")
                }
            }
            return@runCatching artistSections
        }

    /**
     * Get the artist page data from YouTube Music
     * @param browseId the artist browseId
     * @return a [Result]<[ArtistPage]> object
     */
    suspend fun artist(browseId: String): Result<ArtistPage> =
        runCatching {
            val response = ytMusic.browse(WEB_REMIX, browseId).body<BrowseResponse>()
            com.maxrave.kotlinytmusicscraper.pages.parseArtistBrowseResponse(browseId, response)
        }

    suspend fun getYouTubePlaylistFullTracksWithSetVideoId(playlistId: String): Result<List<Pair<SongItem, String>>> =
        runCatching {
            val plId = if (playlistId.startsWith("VL")) playlistId else "VL$playlistId"
            // SongItem / SetVideoId
            val listPair = mutableListOf<Pair<SongItem, String>>()
            val response = ytMusic.playlist(plId).body<BrowseResponse>()
            listPair.addAll(
                response.fromPlaylistToTrackWithSetVideoId(),
            )
            var continuation = response.getPlaylistContinuation()
            // A token seen twice would loop forever.
            val seenContinuations = mutableSetOf<String>()
            while (continuation != null && seenContinuations.add(continuation)) {
                // A page that fails ends the walk but keeps the pages already read, rather than
                // failing the whole result.
                val continuationResponse =
                    runCatching {
                        ytMusic
                            .browse(
                                client = WEB_REMIX,
                                setLogin = true,
                                params = null,
                                continuation = continuation,
                            ).body<BrowseResponse>()
                    }.getOrNull() ?: break
                // Continuation pages carry their rows in a different shape from the first page:
                // read with the first-page parser they yielded nothing, so every track past the
                // first page (100) was missing.
                listPair.addAll(
                    continuationResponse.fromPlaylistContinuationToTrackWithSetVideoId(),
                )
                continuation = continuationResponse.getPlaylistContinuation()
            }

            return@runCatching listPair
        }

    suspend fun getSuggestionsTrackForPlaylist(playlistId: String): Result<Pair<String?, List<SongItem>?>?> =
        runCatching {
            val initialResponse =
                ytMusic
                    .playlist(
                        if (playlistId.startsWith("VL")) playlistId else "VL$playlistId",
                    ).body<BrowseResponse>()
            if (initialResponse.hasReloadParams()) {
                return@runCatching Pair(initialResponse.getReloadParams(), initialResponse.getSuggestionSongItems())
            }
            var continuation =
                initialResponse.getPlaylistSectionContinuation()
                    ?: initialResponse.getPlaylistContinuation()
            Logger.d(TAG, "YouTube: getSuggestionsTrackForPlaylist: $continuation")
            // A token seen twice would loop forever.
            val seenContinuations = mutableSetOf<String>()
            var pages = 0
            while (continuation != null && seenContinuations.add(continuation) && pages < 4) {
                pages++
                val continuationResponse =
                    ytMusic
                        .browse(
                            client = WEB_REMIX,
                            setLogin = true,
                            params = "wAEB",
                            continuation = continuation,
                        ).body<BrowseResponse>()
                Logger.d(TAG, "YouTube: getSuggestionsTrackForPlaylist: ${continuationResponse.getReloadParams()}")
                if (continuationResponse.hasReloadParams()) {
                    return@runCatching Pair(continuationResponse.getReloadParams(), continuationResponse.getSuggestionSongItems())
                } else {
                    continuation =
                        continuationResponse.getPlaylistExtrasNextContinuation()
                            ?: continuationResponse.getContinuePlaylistContinuation()
                }
            }
            return@runCatching null
        }.onFailure { if (it is CancellationException) throw it }

    data class PlaylistExtrasData(
        val reloadParams: String? = null,
        val suggestions: List<SongItem> = emptyList(),
        val relatedPlaylists: List<PlaylistItem> = emptyList(),
    )

    suspend fun getPlaylistSuggestionsAndRelated(
        playlistId: String,
        initialContinuation: String? = null,
        initialExtras: PlaylistExtrasData? = null,
    ): Result<PlaylistExtrasData> =
        runCatching {
            var reloadParams = initialExtras?.reloadParams
            val suggestions = mutableListOf<SongItem>()
            if (initialExtras != null) {
                suggestions.addAll(initialExtras.suggestions)
            }
            val relatedPlaylists = mutableListOf<PlaylistItem>()
            if (initialExtras != null) {
                relatedPlaylists.addAll(initialExtras.relatedPlaylists)
            }

            if (reloadParams != null && relatedPlaylists.isNotEmpty()) {
                return@runCatching PlaylistExtrasData(
                    reloadParams = reloadParams,
                    suggestions = suggestions,
                    relatedPlaylists = relatedPlaylists,
                )
            }

            var continuation: String? = initialContinuation
            if (continuation == null) {
                val initialResponse =
                    ytMusic
                        .playlist(
                            if (playlistId.startsWith("VL")) playlistId else "VL$playlistId",
                        ).body<BrowseResponse>()
                if (reloadParams == null) {
                    reloadParams = initialResponse.getReloadParams()
                    if (reloadParams != null) {
                        suggestions.addAll(initialResponse.getSuggestionSongItems())
                    }
                }
                val initialRelated = initialResponse.getRelatedPlaylistItems()
                if (initialRelated.isNotEmpty()) {
                    val existingIds = relatedPlaylists.mapTo(HashSet()) { it.id }
                    initialRelated.filterTo(relatedPlaylists) { it.id !in existingIds }
                }
                continuation = initialResponse.getPlaylistSectionContinuation()
            }

            val seenContinuations = mutableSetOf<String>()
            var pages = 0
            while (continuation != null && seenContinuations.add(continuation) && pages < 4) {
                pages++
                val continuationResponse =
                    ytMusic
                        .browse(
                            client = WEB_REMIX,
                            setLogin = true,
                            params = "wAEB",
                            continuation = continuation,
                        ).body<BrowseResponse>()
                if (reloadParams == null && continuationResponse.hasReloadParams()) {
                    reloadParams = continuationResponse.getReloadParams()
                    suggestions.addAll(continuationResponse.getSuggestionSongItems())
                }
                val pageRelated = continuationResponse.getRelatedPlaylistItems()
                if (pageRelated.isNotEmpty()) {
                    val existingIds = relatedPlaylists.mapTo(HashSet()) { it.id }
                    pageRelated.filterTo(relatedPlaylists) { it.id !in existingIds }
                }
                if (reloadParams != null && relatedPlaylists.isNotEmpty()) {
                    break
                }
                continuation = continuationResponse.getPlaylistExtrasNextContinuation()
            }
            PlaylistExtrasData(
                reloadParams = reloadParams,
                suggestions = suggestions,
                relatedPlaylists = relatedPlaylists,
            )
        }.onFailure { if (it is CancellationException) throw it }

    suspend fun getPlaylistFullTracks(playlistId: String): Result<List<SongItem>> =
        runCatching {
            val songs = mutableListOf<SongItem>()
            val response = ytMusic.playlist(playlistId).body<BrowseResponse>()
            songs.addAll(
                response.fromPlaylistToTrack(),
            )
            var continuation = response.getPlaylistContinuation()
            // A token seen twice would loop forever.
            val seenContinuations = mutableSetOf<String>()
            while (continuation != null && seenContinuations.add(continuation)) {
                val continuationResponse =
                    ytMusic
                        .browse(
                            client = WEB_REMIX,
                            setLogin = true,
                            params = null,
                            continuation = continuation,
                        ).body<BrowseResponse>()
                songs.addAll(
                    continuationResponse.fromPlaylistContinuationToTracks(),
                )
                continuation = continuationResponse.getContinuePlaylistContinuation()
            }
            return@runCatching songs
        }

    /**
     * Get the playlist page data from YouTube Music
     * @param playlistId the playlistId
     * @return a [Result]<[PlaylistPage]> object
     */
    suspend fun playlist(playlistId: String): Result<PlaylistPage> =
        runCatching {
            val response =
                ytMusic
                    .browse(
                        client = WEB_REMIX,
                        browseId = "VL$playlistId",
                        setLogin = true,
                    ).body<BrowseResponse>()
            val header =
                response.header?.musicDetailHeaderRenderer
                    ?: response.header
                        ?.musicEditablePlaylistDetailHeaderRenderer
                        ?.header
                        ?.musicDetailHeaderRenderer!!
            PlaylistPage(
                playlist =
                    PlaylistItem(
                        id = playlistId,
                        title =
                            header.title.runs
                                ?.firstOrNull()
                                ?.text!!,
                        author =
                            header.subtitle.runs?.getOrNull(2)?.let {
                                Artist(
                                    name = it.text,
                                    id = it.navigationEndpoint?.browseEndpoint?.browseId,
                                )
                            },
                        songCountText =
                            header.secondSubtitle.runs
                                ?.firstOrNull()
                                ?.text,
                        thumbnail = header.thumbnail.croppedSquareThumbnailRenderer?.getThumbnailUrl()!!,
                        playEndpoint = null,
                        shuffleEndpoint =
                            header.menu.menuRenderer.topLevelButtons
                                ?.firstOrNull()
                                ?.buttonRenderer
                                ?.navigationEndpoint
                                ?.watchPlaylistEndpoint!!,
                        radioEndpoint =
                            header.menu.menuRenderer.items
                                .find {
                                    it.menuNavigationItemRenderer?.icon?.iconType == "MIX"
                                }?.menuNavigationItemRenderer
                                ?.navigationEndpoint
                                ?.watchPlaylistEndpoint!!,
                    ),
                songs =
                    response.contents
                        ?.singleColumnBrowseResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.firstOrNull()
                        ?.musicPlaylistShelfRenderer
                        ?.contents
                        ?.mapNotNull {
                            PlaylistPage.fromMusicResponsiveListItemRenderer(it.musicResponsiveListItemRenderer)
                        }!!,
                songsContinuation =
                    response.contents.singleColumnBrowseResultsRenderer.tabs
                        .firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.firstOrNull()
                        ?.musicPlaylistShelfRenderer
                        ?.continuations
                        ?.getContinuation(),
                continuation =
                    response.contents.singleColumnBrowseResultsRenderer.tabs
                        .firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.continuations
                        ?.getContinuation(),
            )
        }

    suspend fun playlistContinuation(continuation: String) =
        runCatching {
            val response =
                ytMusic
                    .browse(
                        client = WEB_REMIX,
                        continuation = continuation,
                        setLogin = true,
                    ).body<BrowseResponse>()
            PlaylistContinuationPage(
                songs =
                    response.continuationContents?.musicPlaylistShelfContinuation?.contents?.mapNotNull {
                        PlaylistPage.fromMusicResponsiveListItemRenderer(it.musicResponsiveListItemRenderer)
                    }!!,
                continuation =
                    response.continuationContents.musicPlaylistShelfContinuation.continuations
                        ?.getContinuation(),
            )
        }

    /**
     * Execute a custom POST request to YouTube Music
     * In SimpMusic, I use this function to parsing Home, Playlist, Album data instead using [album], [playlist], [artist] function
     * @param browseId the browseId (such as "FEmusic_home", "VL$playlistId", etc.)
     * @param params the params
     * @param continuation the continuation token
     * @param country the country code
     * @param setLogin if true, the function will set the cookie and authentication header
     * @return a [Result]<[BrowseResponse]> object
     */
    suspend fun customQuery(
        browseId: String?,
        params: String? = null,
        continuation: String? = null,
        country: String? = null,
        setLogin: Boolean = true,
    ) = runCatching {
        ytMusic.browse(WEB_REMIX, browseId, params, continuation, country, setLogin).body<BrowseResponse>()
    }

    /**
     * Get the related data of a song from YouTube Music
     * @param videoId the videoId of song
     * @return a [Result]<[NextResponse]> object
     */
    suspend fun nextCustom(videoId: String) =
        runCatching {
            ytMusic.nextCustom(WEB_REMIX, videoId).body<NextResponse>()
        }

    /**
     * Get Skip Segments from SponsorBlock
     * @param videoId the videoId of song
     * @return a [Result]<[List]<[SkipSegments]>> object
     */
    suspend fun getSkipSegments(videoId: String): Result<List<SkipSegments>> =
        runCatching {
            ytMusic.getSkipSegments(videoId).body<List<SkipSegments>>()
        }

    suspend fun checkForGithubReleaseUpdate(): Result<GithubResponse> =
        runCatching {
            ytMusic.checkForGithubReleaseUpdate().body<GithubResponse>()
        }

    suspend fun checkForFdroidUpdate(): Result<FdroidResponse> =
        runCatching {
            ytMusic.checkForFdroidUpdate().body<FdroidResponse>()
        }

    /**
     * SHA-256 of our release signing certificates: F-Droid ships the APK we sign, so it pins our keys.
     * The field is either one inline value or a YAML list (`- <hex>` per line), e.g. after a key rotation.
     */
    suspend fun getFdroidSigningKeys(): Result<List<String>> =
        runCatching {
            val metadata = ytMusic.fdroidMetadata().bodyAsText()
            val field = checkNotNull(Regex("""AllowedAPKSigningKeys:((?:\s*-?\s*[0-9a-f]{64})+)""").find(metadata)).groupValues[1]
            Regex("[0-9a-f]{64}").findAll(field).map { it.value }.toList()
        }

    suspend fun newRelease(): Result<ExplorePage> =
        runCatching {
            val response =
                ytMusic.browse(WEB_REMIX, browseId = "FEmusic_new_releases").body<BrowseResponse>()
            ExplorePage(
                released =
                    response.contents
                        ?.singleColumnBrowseResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.firstOrNull()
                        ?.musicCarouselShelfRenderer
                        ?.contents
                        ?.mapNotNull { it.musicTwoRowItemRenderer }
                        ?.mapNotNull(RelatedPage::fromMusicTwoRowItemRenderer)
                        .orEmpty()
                        .mapNotNull {
                            if (it.type == YTItemType.ALBUM) it as? AlbumItem else null
                        },
                musicVideo =
                    response.contents
                        ?.singleColumnBrowseResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.lastOrNull()
                        ?.musicCarouselShelfRenderer
                        ?.contents
                        ?.mapNotNull {
                            it.musicTwoRowItemRenderer
                        }?.mapNotNull(
                            ArtistPage::fromMusicTwoRowItemRenderer,
                        ).orEmpty()
                        .mapNotNull {
                            if (it.type == YTItemType.VIDEO) it as? VideoItem else null
                        },
                // The same shelf released is read from above.
                releasedMoreEndpoint =
                    response.contents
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
                        ?.moreContentButton
                        ?.buttonRenderer
                        ?.navigationEndpoint
                        ?.browseEndpoint,
                // The same shelf musicVideo is read from above.
                musicVideoMoreEndpoint =
                    response.contents
                        ?.singleColumnBrowseResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.lastOrNull()
                        ?.musicCarouselShelfRenderer
                        ?.header
                        ?.musicCarouselShelfBasicHeaderRenderer
                        ?.moreContentButton
                        ?.buttonRenderer
                        ?.navigationEndpoint
                        ?.browseEndpoint,
            )
        }

    suspend fun moodAndGenres(): Result<List<MoodAndGenres>> =
        runCatching {
            val response = ytMusic.browse(WEB_REMIX, browseId = "FEmusic_moods_and_genres").body<BrowseResponse>()
            response.contents
                ?.singleColumnBrowseResultsRenderer
                ?.tabs
                ?.firstOrNull()
                ?.tabRenderer
                ?.content
                ?.sectionListRenderer
                ?.contents!!
                .mapNotNull(MoodAndGenres.Companion::fromSectionListRendererContent)
        }

    suspend fun browse(
        browseId: String,
        params: String?,
        // The localized label YouTube puts ahead of a song's artists on mixed shelves ("Bài hát"
        // in Vietnamese). Left at its English default, every other language reads it as the artist.
        songString: String = "Song",
    ): Result<BrowseResult> =
        runCatching {
            val response = ytMusic.browse(WEB_REMIX, browseId = browseId, params = params).body<BrowseResponse>()
            BrowseResult(
                title =
                    response.header
                        ?.musicHeaderRenderer
                        ?.title
                        ?.runs
                        ?.firstOrNull()
                        ?.text,
                items =
                    response.contents
                        ?.singleColumnBrowseResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.mapNotNull { browseSection(it, songString) }
                        .orEmpty(),
            )
        }

    // The shelf kinds Metrolist's YouTube.browse() reads — grid, carousel (immersive carousels land
    // here too, via @JsonNames), music shelf and playlist shelf — plus the mood buttons of the
    // FEmusic_moods_and_genres page. Anything else carries nothing a "More" page shows.
    private fun browseSection(
        content: SectionListRenderer.Content,
        songString: String,
    ): BrowseResult.Item? =
        when {
            content.gridRenderer != null -> {
                BrowseResult.Item(
                    title =
                        content.gridRenderer.header
                            ?.gridHeaderRenderer
                            ?.title
                            ?.runs
                            ?.firstOrNull()
                            ?.text,
                    items =
                        content.gridRenderer.items
                            .mapNotNull(GridRenderer.Item::musicTwoRowItemRenderer)
                            .mapNotNull { RelatedPage.fromMusicTwoRowItemRenderer(it, songString) },
                    moods =
                        content.gridRenderer.items
                            .mapNotNull(GridRenderer.Item::musicNavigationButtonRenderer)
                            .mapNotNull(MoodAndGenres.Companion::fromMusicNavigationButtonRenderer),
                )
            }

            content.musicCarouselShelfRenderer != null -> {
                BrowseResult.Item(
                    title =
                        content.musicCarouselShelfRenderer.header
                            ?.musicCarouselShelfBasicHeaderRenderer
                            ?.title
                            ?.runs
                            ?.firstOrNull()
                            ?.text,
                    items =
                        content.musicCarouselShelfRenderer.contents.mapNotNull { item ->
                            item.musicTwoRowItemRenderer?.let { RelatedPage.fromMusicTwoRowItemRenderer(it, songString) }
                                ?: item.musicResponsiveListItemRenderer?.let(::browseListItem)
                                ?: item.musicMultiRowListItemRenderer?.let(::browseEpisode)
                        },
                    moods =
                        content.musicCarouselShelfRenderer.contents
                            .mapNotNull(MusicCarouselShelfRenderer.Content::musicNavigationButtonRenderer)
                            .mapNotNull(MoodAndGenres.Companion::fromMusicNavigationButtonRenderer),
                )
            }

            content.musicShelfRenderer != null -> {
                BrowseResult.Item(
                    title =
                        content.musicShelfRenderer.title
                            ?.runs
                            ?.firstOrNull()
                            ?.text,
                    items =
                        content.musicShelfRenderer.contents.orEmpty().mapNotNull { item ->
                            item.musicResponsiveListItemRenderer?.let(::browseListItem)
                                ?: item.musicMultiRowListItemRenderer?.let(::browseEpisode)
                        },
                )
            }

            content.musicPlaylistShelfRenderer != null -> {
                BrowseResult.Item(
                    title = null,
                    items =
                        content.musicPlaylistShelfRenderer.contents.orEmpty().mapNotNull { item ->
                            item.musicResponsiveListItemRenderer?.let(::browseListItem)
                        },
                )
            }

            else -> {
                null
            }
        }

    // Metrolist tries a lenient library parser and then RelatedPage's. The search parser reads every
    // item kind but gives up on a row missing its menu or play button; RelatedPage's catches those
    // rows when they are plain tracks.
    private fun browseListItem(renderer: MusicResponsiveListItemRenderer): YTItem? =
        SearchPage.toYTItem(renderer) ?: RelatedPage.fromMusicResponsiveListItemRenderer(renderer)

    // A podcast episode, played like a track — the same fields HomeParser reads for one.
    private fun browseEpisode(row: MusicShelfRenderer.Content.MusicMultiRowListItemRenderer): YTItem? =
        SongItem(
            id = row.onTap?.watchEndpoint?.videoId ?: return null,
            title =
                row.title
                    ?.runs
                    ?.firstOrNull()
                    ?.text ?: return null,
            artists = emptyList(),
            thumbnail = row.thumbnail?.musicThumbnailRenderer?.getThumbnailUrl() ?: return null,
        )

    suspend fun getFullMetadata(videoId: String): Result<YouTubeInitialPage> =
        runCatching {
            val ytScrape = ytMusic.scrapeYouTube(videoId).body<String>()
            var response = ""
            val ksoupHtmlParser =
                KsoupHtmlParser(
                    object : KsoupHtmlHandler {
                        override fun onText(text: String) {
                            super.onText(text)
                            if (text.contains("var ytInitialPlayerResponse")) {
                                val temp = text.replace("var ytInitialPlayerResponse = ", "").dropLast(1)
                                Logger.d("Scrape", "Temp $temp")
                                response = temp.trimIndent()
                            }
                        }
                    },
                )
            ksoupHtmlParser.write(ytScrape)
            ksoupHtmlParser.end()
            val json = Json { ignoreUnknownKeys = true }
            return@runCatching json.decodeFromString<YouTubeInitialPage>(response)
        }

    suspend fun getLikedInfo(videoId: String): Result<LikeStatus> =
        runCatching {
            val response =
                withTimeoutOrNull(6_000L) {
                    ytMusic
                        .next(
                            WEB_REMIX,
                            videoId,
                            null,
                            null,
                            null,
                            null,
                            null,
                        ).body<NextAndroidMusicResponse>()
                } ?: error("Timed out fetching like status for $videoId")
            val likeStatus =
                response.playerOverlays
                    ?.playerOverlayRenderer
                    ?.actions
                    ?.find { it.likeButtonRenderer != null }
                    ?.likeButtonRenderer
                    ?.likeStatus
                    ?.toLikeStatus()
            Logger.d("YouTube", "Like status: $likeStatus")
            return@runCatching likeStatus ?: LikeStatus.INDIFFERENT
        }

    suspend fun getSongInfo(videoId: String): Result<SongInfo> =
        runCatching {
            coroutineScope {
                val nextDeferred =
                    async {
                        withTimeoutOrNull(8_000L) {
                            ytMusic.next(WEB, videoId, null, null, null, null, null).body<NextResponse>()
                        } ?: error("Timed out fetching song info for $videoId")
                    }
                val rydDeferred =
                    async {
                        withTimeoutOrNull(2_500L) {
                            runCatching {
                                ytMusic.returnYouTubeDislike(videoId).body<ReturnYouTubeDislikeResponse>()
                            }.getOrNull()
                        }
                    }
                buildSongInfoFromNext(videoId, nextDeferred.await(), rydDeferred.await())
            }
        }

    /**
     * A track's comments, from the Comments tab of YouTube Music's own watch page: the first page
     * and its header. Null when the track has none: comments turned off, or a live stream that only
     * has its chat. Signed in, the comments carry the like, dislike and reply commands.
     */
    suspend fun comments(videoId: String): Result<CommentsPage?> =
        runCatching {
            val next = ytMusic.next(WEB_REMIX, videoId, null, null, null, null).body<NextResponse>()
            val token = CommentsPageParser.commentsTabToken(next) ?: return@runCatching null
            CommentsPageParser
                .parse(ytMusic.next(WEB_REMIX, null, null, null, null, null, token).body<CommentsResponse>())
                .takeIf { it.header != null || it.comments.isNotEmpty() }
        }

    /** Whatever a comments token loads: the next page, a thread's replies, or more of them. */
    suspend fun commentsPage(token: String): Result<CommentsPage> =
        runCatching {
            CommentsPageParser.parse(ytMusic.next(WEB_REMIX, null, null, null, null, null, token).body<CommentsResponse>())
        }

    /** Posts a comment. The result is the comment as YouTube made it, or null when its answer did not carry it. */
    suspend fun createComment(
        createCommentParams: String,
        text: String,
    ): Result<CommentItem?> =
        runCatching {
            CommentsPageParser.parseCreated(ytMusic.createComment(createCommentParams, text).body<CommentsResponse>())
        }

    suspend fun createCommentReply(
        createReplyParams: String,
        text: String,
    ): Result<CommentItem?> =
        runCatching {
            CommentsPageParser.parseCreated(ytMusic.createCommentReply(createReplyParams, text).body<CommentsResponse>())
        }

    /** Like, dislike, or undo either: [action] is the token the comment's toolbar carries for it. */
    suspend fun performCommentAction(action: String): Result<Unit> =
        runCatching {
            ytMusic.performCommentAction(action)
            Unit
        }

    private suspend fun getVisitorData(
        videoId: String,
        playlistId: String?,
    ): Triple<String, String, PlayerResponse.PlaybackTracking?> {
        try {
            val pId = if (playlistId?.startsWith("VL") == true) playlistId.removeRange(0..1) else playlistId
            val ghostRequest = ytMusic.ghostRequest(videoId, pId)
            val cookie =
                "PREF=hl=en&tz=UTC; SOCS=CAI; ${
                    ghostRequest.headers
                        .getAll("set-cookie")
                        ?.map {
                            it.split(";").first()
                        }?.filter {
                            it.lastOrNull() != '='
                        }?.joinToString("; ")
                }"
            var response = ""
            var data = ""
            val ksoupHtmlParser =
                KsoupHtmlParser(
                    object : KsoupHtmlHandler {
                        override fun onText(text: String) {
                            super.onText(text)
                            if (text.contains("var ytInitialPlayerResponse")) {
                                val temp = text.replace("var ytInitialPlayerResponse = ", "").split(";var").firstOrNull()
                                temp?.let {
                                    response = it.trimIndent()
                                }
                            } else if (text.contains("var ytInitialData = ")) {
                                val temp = text.replace("var ytInitialData = ", "").dropLast(1)
                                temp.let {
                                    data = it.trimIndent()
                                }
                            }
                        }
                    },
                )
            ksoupHtmlParser.write(ghostRequest.bodyAsText())
            ksoupHtmlParser.end()
            val ytInitialData = poTokenJsonDeserializer.decodeFromString<GhostResponse>(data)
            val ytInitialPlayerResponse = poTokenJsonDeserializer.decodeFromString<GhostResponse>(response)
            val playbackTracking = ytInitialPlayerResponse.playbackTracking
            val loggedIn =
                ytInitialData.responseContext.serviceTrackingParams
                    ?.find { it.service == "GFEEDBACK" }
                    ?.params
                    ?.find { it.key == "logged_in" }
                    ?.value == "1"
            Logger.d(TAG, "Logged In $loggedIn")
            val visitorData =
                ytInitialPlayerResponse.responseContext.serviceTrackingParams
                    ?.find { it.service == "GFEEDBACK" }
                    ?.params
                    ?.find { it.key == "visitor_data" }
                    ?.value
                    ?: ytInitialData.responseContext.webResponseContextExtensionData
                        ?.ytConfigData
                        ?.visitorData
            Logger.d(TAG, "Visitor Data $visitorData")
            Logger.d(TAG, "YouTube cookie updated (length=${cookie.length})")
            Logger.d(TAG, "Playback Tracking $playbackTracking")
            return Triple(cookie, visitorData ?: this@YouTube.visitorData ?: "", playbackTracking)
        } catch (e: Exception) {
            e.printStackTrace()
            return Triple("", "", null)
        }
    }

    suspend fun newPipePlayer(
        videoId: String,
        tempRes: PlayerResponse,
        preferredAudioLanguage: String? = null,
        prefetchedStreams: List<Pair<Int, String>>? = null,
    ): PlayerResponse? {
        val listUrlSig = mutableListOf<String>()
        var decodedSigResponse: PlayerResponse?
        var sigResponse: PlayerResponse?
        Logger.d(TAG, "YouTube TempRes ${tempRes.playabilityStatus}")
        if (tempRes.playabilityStatus.status != "OK") {
            return null
        } else {
            sigResponse = tempRes
        }
        // [prefetchedStreams] is the same extraction [player] starts alongside its player
        // request; without it (any other caller) the extraction happens here, as before.
        val streamsList =
            (prefetchedStreams ?: ytMusic.getNewPipePlayer(videoId)).orderByAudioTrack(preferredAudioLanguage)
        if (streamsList.isEmpty()) return null

        decodedSigResponse =
            sigResponse.copy(
                streamingData =
                    sigResponse.streamingData?.copy(
                        formats =
                            sigResponse.streamingData.formats?.map { format ->
                                val url = streamsList.find { it.first == format.itag }?.second
                                format.copy(
                                    url = url,
                                    contentLength = url?.let(::contentLengthOf) ?: format.contentLength,
                                )
                            },
                        adaptiveFormats =
                            sigResponse.streamingData.adaptiveFormats.map { adaptiveFormats ->
                                val url = streamsList.find { it.first == adaptiveFormats.itag }?.second
                                adaptiveFormats.copy(
                                    url = url,
                                    contentLength = url?.let(::contentLengthOf) ?: adaptiveFormats.contentLength,
                                )
                            },
                        hlsManifestUrl = streamsList.firstOrNull { it.first == 96 }?.second,
                    ),
            )
        decodedSigResponse =
            decodedSigResponse.copy(
                streamingData =
                    decodedSigResponse.streamingData?.copy(
                        formats =
                            decodedSigResponse.streamingData.formats?.let { formats ->
                                val copy = formats.toMutableList()
                                streamsList
                                    .filter {
                                        isManifestUrl(it.second)
                                    }.forEach { manifest ->
                                        copy.add(
                                            PlayerResponse.StreamingData.Format(
                                                itag = manifest.first,
                                                url = manifest.second,
                                                mimeType = "",
                                                bitrate = 0,
                                                width = if (manifest.first == 96) 1920 else 1080,
                                                height = if (manifest.first == 96) 1080 else 720,
                                                contentLength = 0,
                                                quality = "",
                                                fps = 0,
                                                qualityLabel = "",
                                                averageBitrate = 0,
                                                audioQuality = "",
                                                approxDurationMs = "",
                                                audioSampleRate = 0,
                                                audioChannels = 0,
                                                loudnessDb = 0.0,
                                                lastModified = 0,
                                                signatureCipher = "",
                                            ),
                                        )
                                    }
                                copy.filter { it.itag != 0 }
                                copy
                            },
                    ),
            )
        listUrlSig.addAll(
            (
                decodedSigResponse
                    .streamingData
                    ?.adaptiveFormats
                    ?.mapNotNull { it.url }
                    ?.toMutableList() ?: mutableListOf()
            ).apply {
                decodedSigResponse
                    .streamingData
                    ?.formats
                    ?.mapNotNull { it.url }
                    ?.let { addAll(it) }
            },
        )
        listUrlSig.forEach {
            Logger.d(TAG, "YouTube NewPipe URL $it")
        }
        // No random-URL HEAD probe on the way out: it taxed every fresh resolution with a
        // serial round-trip, and one dead URL among formats nobody picked (or any network
        // error during the HEAD, which is403Url reads as a 403) threw the whole resolution
        // away. A URL that turns out dead is found by the player's own load instead, which
        // already answers a 403 by dropping the stored format and re-resolving.
        if (listUrlSig.isNotEmpty()) {
            Logger.d(TAG, "YouTube NewPipe Found URL")
            return decodedSigResponse
        } else {
            Logger.d(TAG, "YouTube NewPipe No URL Found")
            return null
        }
    }

    fun isManifestUrl(url: String): Boolean = url.contains(".m3u8") || url.contains(".mpd") || url.contains("manifest")

    /**
     * The HLS playlist a live broadcast plays from — see [Ytmusic.liveStreamPlayer] for which
     * client asks for it and why. Read as plain JSON: only one field is needed, and that client's
     * response is not guaranteed to fit [PlayerResponse]'s non-null fields.
     */
    private suspend fun liveStreamHlsUrl(videoId: String): String? =
        runCatching {
            // A fresh visitor id every time, fetched without the session (sw.js_data sends no
            // cookie), so this cookie-less request stays anonymous end to end — see
            // Ytmusic.liveStreamPlayer.
            val anonymousVisitorData =
                visitorData() ?: run {
                    Logger.w(TAG, "No anonymous visitorData for the live stream request of $videoId")
                    return@runCatching null
                }
            val response = ytMusic.liveStreamPlayer(videoId, anonymousVisitorData).body<JsonObject>()
            val status =
                response["playabilityStatus"]
                    ?.jsonObject
                    ?.get("status")
                    ?.jsonPrimitive
                    ?.contentOrNull
            if (status != "OK") {
                Logger.w(TAG, "Live stream request for $videoId: $status")
                return@runCatching null
            }
            response["streamingData"]
                ?.jsonObject
                ?.get("hlsManifestUrl")
                ?.jsonPrimitive
                ?.contentOrNull
        }.onFailure {
            Logger.w(TAG, "Live stream request failed for $videoId: ${it.message}")
        }.getOrNull()
            ?.also { Logger.d(TAG, "live HLS from the Android client for $videoId") }

    /**
     * This response reduced to what a live broadcast plays from: its HLS playlist and nothing else.
     * The fixed-length formats are dropped so nothing downstream picks one by mistake, and the status
     * reads OK because the playlist came from an extractor even when this client was refused.
     */
    private fun PlayerResponse.asLiveStream(liveHlsUrl: String): PlayerResponse =
        copy(
            playabilityStatus = playabilityStatus.copy(status = "OK", reason = null),
            streamingData =
                (
                    streamingData ?: PlayerResponse.StreamingData(
                        hlsManifestUrl = null,
                        formats = null,
                        adaptiveFormats = emptyList(),
                        expiresInSeconds = 0,
                    )
                ).copy(
                    hlsManifestUrl = liveHlsUrl,
                    formats = emptyList(),
                    adaptiveFormats = emptyList(),
                ),
        )

    @OptIn(ExperimentalTime::class)
    /**
     * One Innertube player request for [client], with the fexp fix-up the response's playback
     * tracking needs. The fix-up only reads fields every client returns, so it applies to
     * whichever client's response ends up being used.
     */
    private suspend fun fetchPlayerResponse(
        client: YouTubeClient,
        videoId: String,
        playlistId: String?,
        cpn: String,
        signatureTimestamp: Int,
        setLogin: Boolean = true,
        timeoutMs: Long = PLAYER_REQUEST_TIMEOUT_MS,
    ): PlayerResponse =
        withTimeoutOrNull(timeoutMs) {
            ytMusic
                .player(
                    client,
                    videoId,
                    playlistId,
                    cpn,
                    signatureTimestamp,
                    setLogin = setLogin,
                    requestTimeoutMs = timeoutMs,
                ).body<PlayerResponse>()
                .let {
                    val fexp =
                        it.streamingData
                            ?.serverAbrStreamingUrl
                            ?.toKmpUri()
                            ?.getQueryParameter("fexp")
                    val playbackTracking = it.playbackTracking
                    val normalizedAudioConfig =
                        it.playerConfig?.audioConfig?.let { audioConfig ->
                            audioConfig.copy(
                                loudnessDb = normalizeLoudnessDbToYtMusicScale(client, audioConfig.loudnessDb),
                                perceptualLoudnessDb = normalizeLoudnessDbToYtMusicScale(client, audioConfig.perceptualLoudnessDb),
                            )
                        }
                    it.copy(
                        playerConfig =
                            normalizedAudioConfig?.let { audioConfig ->
                                it.playerConfig?.copy(audioConfig = audioConfig)
                            } ?: it.playerConfig,
                        playbackTracking =
                            playbackTracking?.copy(
                                atrUrl =
                                    playbackTracking.atrUrl?.copy(
                                        baseUrl =
                                            playbackTracking.atrUrl.baseUrl
                                                ?.toKmpUri()
                                                ?.buildUpon()
                                                ?.apply {
                                                    if (fexp != null) {
                                                        appendQueryParameter("fexp", fexp)
                                                    }
                                                }?.build()
                                                ?.toString(),
                                    ),
                                videostatsPlaybackUrl =
                                    playbackTracking.videostatsPlaybackUrl?.copy(
                                        baseUrl =
                                            playbackTracking.videostatsPlaybackUrl.baseUrl
                                                ?.toKmpUri()
                                                ?.buildUpon()
                                                ?.apply {
                                                    if (fexp != null) {
                                                        appendQueryParameter("fexp", fexp)
                                                    }
                                                }?.build()
                                                ?.toString(),
                                    ),
                                videostatsWatchtimeUrl =
                                    playbackTracking.videostatsWatchtimeUrl?.copy(
                                        baseUrl =
                                            playbackTracking.videostatsWatchtimeUrl.baseUrl
                                                ?.toKmpUri()
                                                ?.buildUpon()
                                                ?.apply {
                                                    if (fexp != null) {
                                                        appendQueryParameter("fexp", fexp)
                                                    }
                                                }?.build()
                                                ?.toString(),
                                    ),
                            ),
                    )
                }
        } ?: throw Exception("Player request timed out after $timeoutMs ms")

    /** Types a player request that failed on both clients: an HTTP answer means YouTube refused; no answer means the network did. */
    private fun playerRequestFailure(
        videoId: String,
        error: Exception,
    ): StreamResolutionException =
        if (error is ResponseException) {
            StreamResolutionException(
                StreamResolutionException.Reason.REFUSED_BY_YOUTUBE,
                "YouTube refused the player request for $videoId (HTTP ${error.response.status.value})",
                error,
            )
        } else {
            StreamResolutionException(
                StreamResolutionException.Reason.NO_NETWORK,
                "The player request for $videoId never got an answer (${error::class.simpleName}: ${error.message})",
                error,
            )
        }

    /** Types a resolution that produced no stream URL, keeping the refusal reason YouTube gave. */
    private fun noStreamFailure(
        videoId: String,
        tempRes: PlayerResponse,
        extractorProducedStreams: Boolean = false,
        botCheckDetected: Boolean = false,
        extractorContentRefusal: String? = null,
    ): StreamResolutionException =
        classifyNoStreamFailure(
            videoId = videoId,
            tempRes = tempRes,
            extractorProducedStreams = extractorProducedStreams,
            botCheckDetected = botCheckDetected,
            isOnline = NetworkCoordinator.isOnline,
            extractorContentRefusal = extractorContentRefusal,
        )

    private sealed interface DirectAudioOutcome {
        data class Success(
            val response: ParsedDirectPlayerResponse,
            val elapsedMs: Long,
            val headLabel: String,
        ) : DirectAudioOutcome

        data class Failure(
            val reason: String,
            val elapsedMs: Long,
            val message: String? = null,
        ) : DirectAudioOutcome
    }

    private sealed interface VisitorDataFetchResult {
        data class Available(val value: String) : VisitorDataFetchResult

        data object Offline : VisitorDataFetchResult

        data object Unavailable : VisitorDataFetchResult
    }

    @OptIn(ExperimentalTime::class)
    private suspend fun getVisionOsVisitorData(): VisitorDataFetchResult {
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val cached = cachedVisionOsVisitorData
        if (!cached.isNullOrBlank() && nowMs - cachedVisionOsVisitorDataAtMs < VISIONOS_VISITOR_DATA_TTL_MS) {
            return VisitorDataFetchResult.Available(cached)
        }
        return visionOsVisitorMutex.withLock {
            val lockedNow = Clock.System.now().toEpochMilliseconds()
            val lockedCached = cachedVisionOsVisitorData
            if (!lockedCached.isNullOrBlank() && lockedNow - cachedVisionOsVisitorDataAtMs < VISIONOS_VISITOR_DATA_TTL_MS) {
                return@withLock VisitorDataFetchResult.Available(lockedCached)
            }
            var offline = false
            val fresh =
                withTimeoutOrNull(2_500L) {
                    try {
                        val raw = ytMusic.visionOsVisitorId().bodyAsText()
                        Json { ignoreUnknownKeys = true }
                            .parseToJsonElement(raw)
                            .jsonObject["responseContext"]
                            ?.jsonObject
                            ?.get("visitorData")
                            ?.jsonPrimitive
                            ?.contentOrNull
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (DirectAudioFastPathState.isOfflineNetworkError(e)) {
                            offline = true
                        }
                        null
                    }
                }
            if (!fresh.isNullOrBlank()) {
                cachedVisionOsVisitorData = fresh
                cachedVisionOsVisitorDataAtMs = Clock.System.now().toEpochMilliseconds()
                VisitorDataFetchResult.Available(fresh)
            } else if (offline) {
                VisitorDataFetchResult.Offline
            } else {
                VisitorDataFetchResult.Unavailable
            }
        }
    }

    private fun invalidateVisionOsVisitorData() {
        cachedVisionOsVisitorData = null
        cachedVisionOsVisitorDataAtMs = 0L
    }

    @OptIn(ExperimentalTime::class)
    private suspend fun fetchVisionOsAudio(
        videoId: String,
        cpn: String,
        preferredAudioLanguage: String?,
        preferredItag: Int? = null,
    ): DirectAudioOutcome {
        val startMs = Clock.System.now().toEpochMilliseconds()
        if (!NetworkCoordinator.isOnline) {
            Logger.d(TAG, "VISIONOS skipped while offline for $videoId")
            return DirectAudioOutcome.Failure("offline", 0L)
        }
        val visitorResult =
            try {
                getVisionOsVisitorData()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (DirectAudioFastPathState.isOfflineNetworkError(e)) {
                    VisitorDataFetchResult.Offline
                } else {
                    VisitorDataFetchResult.Unavailable
                }
            }
        val anonVisitor =
            when (visitorResult) {
                is VisitorDataFetchResult.Available -> visitorResult.value
                VisitorDataFetchResult.Offline -> {
                    val elapsed = Clock.System.now().toEpochMilliseconds() - startMs
                    Logger.d(TAG, "VISIONOS visitorData skipped while offline for $videoId")
                    return DirectAudioOutcome.Failure("offline", elapsed)
                }
                VisitorDataFetchResult.Unavailable -> {
                    val elapsed = Clock.System.now().toEpochMilliseconds() - startMs
                    Logger.w(TAG, "VISIONOS visitorData unavailable for $videoId; falling back to BravePipe")
                    if (directAudioFastPath.recordTransportFailure(Clock.System.now().toEpochMilliseconds())) {
                        invalidateVisionOsVisitorData()
                    }
                    return DirectAudioOutcome.Failure("no_visitor", elapsed)
                }
            }
        val rawBody =
            try {
                withTimeoutOrNull(VISIONOS_FAST_PATH_TIMEOUT_MS) {
                    ytMusic.visionOsPlayer(videoId, anonVisitor, cpn).bodyAsText()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val elapsed = Clock.System.now().toEpochMilliseconds() - startMs
                if (DirectAudioFastPathState.isOfflineNetworkError(e)) {
                    NetworkCoordinator.recordOfflineOrDnsError(
                        nowMs = Clock.System.now().toEpochMilliseconds(),
                        error = e,
                        knownOfficialYouTubeHost = true,
                    )
                    Logger.d(TAG, "VISIONOS player request skipped while offline for $videoId")
                    return DirectAudioOutcome.Failure("offline", elapsed)
                }
                Logger.w(TAG, "VISIONOS player request failed for $videoId (${e.message})")
                if (directAudioFastPath.recordTransportFailure(Clock.System.now().toEpochMilliseconds())) {
                    invalidateVisionOsVisitorData()
                }
                return DirectAudioOutcome.Failure("err", elapsed)
            }
        val elapsed = Clock.System.now().toEpochMilliseconds() - startMs
        if (rawBody == null) {
            directAudioFastPath.recordTransportFailure(Clock.System.now().toEpochMilliseconds())
            return DirectAudioOutcome.Failure("timeout", elapsed)
        }
        val parsed = DirectAudioFastPathParser.parsePlayerJson(rawBody)
        if (parsed == null) {
            Logger.w(TAG, "VISIONOS response parse failed for $videoId; cooling down (backoff 15m→30m→60m)")
            invalidateVisionOsVisitorData()
            directAudioFastPath.markFailedOrRejected(Clock.System.now().toEpochMilliseconds())
            return DirectAudioOutcome.Failure("parse_err", elapsed)
        }
        if (parsed.isLive) {
            return DirectAudioOutcome.Failure("live", elapsed)
        }
        if (parsed.status != "OK") {
            Logger.w(TAG, "VISIONOS refused $videoId (${parsed.status}: ${parsed.reason})")
            if (DirectAudioFastPathState.isBotCheck(parsed.status, parsed.reason)) {
                val nowMs = Clock.System.now().toEpochMilliseconds()
                directAudioFastPath.markBotCheck(nowMs)
                StreamHealthRegistry.markBotCheck(nowMs)
            } else if (!DirectAudioFastPathState.isPerTrackPlayabilityRefusal(parsed.status)) {
                invalidateVisionOsVisitorData()
                directAudioFastPath.markFailedOrRejected(Clock.System.now().toEpochMilliseconds())
            }
            return DirectAudioOutcome.Failure(parsed.status.lowercase(), elapsed, message = parsed.reason)
        }
        val directStreams = DirectAudioFastPathParser.extractDirectAudioStreams(parsed)
        val probeUrl = DirectAudioFastPathParser.pickHeadProbeUrl(directStreams, preferredAudioLanguage, preferredItag)
        if (probeUrl == null) {
            directAudioFastPath.markFailedOrRejected(Clock.System.now().toEpochMilliseconds())
            return DirectAudioOutcome.Failure("no_audio", elapsed)
        }
        val effectiveProbeUrl =
            if (cpn.isNotBlank() && !probeUrl.contains("cpn=")) {
                "$probeUrl&cpn=$cpn"
            } else {
                probeUrl
            }
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val headLabel =
            if (directAudioFastPath.isTrusted(nowMs)) {
                "head=skip"
            } else {
                when (val probe = ytMusic.probeStreamUrl(effectiveProbeUrl)) {
                    StreamProbeResult.Reachable -> {
                        directAudioFastPath.markTrusted(Clock.System.now().toEpochMilliseconds())
                        "head=ok"
                    }
                    is StreamProbeResult.Rejected -> {
                        val enteredCooldown =
                            directAudioFastPath.recordHeadRejected(
                                videoId = videoId,
                                nowMs = Clock.System.now().toEpochMilliseconds(),
                            )
                        if (enteredCooldown) {
                            invalidateVisionOsVisitorData()
                            Logger.w(
                                TAG,
                                "VISIONOS direct URL rejected (HTTP ${probe.httpCode}) for $videoId (2nd distinct track); cooling down (backoff 3m→10m→30m)",
                            )
                        } else {
                            Logger.w(
                                TAG,
                                "VISIONOS direct URL rejected (HTTP ${probe.httpCode}) for $videoId; revoking trust and keeping VISIONOS available for next track",
                            )
                        }
                        return DirectAudioOutcome.Failure(
                            "head_http_${probe.httpCode}",
                            Clock.System.now().toEpochMilliseconds() - startMs,
                        )
                    }
                    is StreamProbeResult.TransportError -> {
                        Logger.d(
                            TAG,
                            "VISIONOS HEAD probe errored (${probe.reason}) for $videoId; allowing unverified stream",
                        )
                        "head=timeout_pass(${probe.reason})"
                    }
                    StreamProbeResult.Cancelled -> {
                        return DirectAudioOutcome.Failure(
                            "cancelled",
                            Clock.System.now().toEpochMilliseconds() - startMs,
                        )
                    }
                }
            }
        return DirectAudioOutcome.Success(
            response = parsed,
            elapsedMs = Clock.System.now().toEpochMilliseconds() - startMs,
            headLabel = headLabel,
        )
    }

    private class ExtractionCancelFlag {
        @kotlin.concurrent.Volatile
        var cancelled: Boolean = false
    }

    private suspend fun extractFallbackStreams(
        videoId: String,
        extractionId: Long,
        requireVideo: Boolean,
        fastFailOnHead403: Boolean = false,
        preferredItag: Int? = null,
        preferredAudioLanguage: String? = null,
        cpn: String? = null,
        allowTrackTierSkip: Boolean = false,
        timeoutMs: Long = EXTRACTOR_OVERALL_TIMEOUT_MS,
    ): List<Pair<Int, String>> {
        val cancelFlag = ExtractionCancelFlag()
        val priorStreamRejected = videoId in directTempRejectedIds.value
        val deferred =
            extractorScope.async {
                ytMusic.getNewPipePlayer(
                    videoId = videoId,
                    extractionId = extractionId,
                    isCancelled = { cancelFlag.cancelled },
                    requireVideo = requireVideo,
                    priorStreamRejected = priorStreamRejected,
                    fastFailOnHead403 = fastFailOnHead403,
                    preferredItag = preferredItag,
                    preferredAudioLanguage = preferredAudioLanguage,
                    cpn = cpn,
                    allowTrackTierSkip = allowTrackTierSkip,
                )
            }
        return try {
            withTimeoutOrNull(timeoutMs) {
                deferred.await()
            } ?: run {
                cancelFlag.cancelled = true
                ytMusic.cancelExtraction(extractionId)
                deferred.cancel()
                Logger.w(TAG, "Extractor timed out after ${timeoutMs}ms for $videoId; cancelled")
                emptyList()
            }
        } catch (e: CancellationException) {
            cancelFlag.cancelled = true
            ytMusic.cancelExtraction(extractionId)
            deferred.cancel()
            throw e
        } catch (e: Exception) {
            Logger.w(TAG, "Extractor failed for $videoId (${e.message}); resolving without it")
            emptyList()
        } finally {
            if (!deferred.isCompleted) {
                cancelFlag.cancelled = true
                ytMusic.cancelExtraction(extractionId)
                deferred.cancel()
            }
        }
    }

    @OptIn(ExperimentalTime::class)
    suspend fun player(
        videoId: String,
        playlistId: String? = null,
        noLogIn: Boolean = false,
        preferredAudioLanguage: String? = null,
        isVideo: Boolean = true,
        preferImmediateDirect: Boolean = false,
        expectedDurationSec: Int? = null,
        knownMusicVideoType: String? = null,
        sendPlaybackTracking: Boolean = true,
        backgroundScope: CoroutineScope? = null,
        registerBackgroundJob: ((Job) -> Unit)? = null,
        onBackgroundTrackingUpdate: (suspend (cpn: String, res: PlayerResponse) -> Unit)? = null,
        preferredItag: Int? = null,
    ): Result<Triple<String?, PlayerResponse, MediaType>> =
        runCatching {
            val cpn =
                (1..16)
                    .map {
                        "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"[
                            Random.nextInt(
                                0,
                                64,
                            ),
                        ]
                    }.joinToString("")

            var decodedSigResponse: PlayerResponse? = null
            val fallbackDailySignatureTimestamp =
                run {
                    val today = Clock.System.todayIn(TimeZone.UTC)
                    val epoch =
                        Instant
                            .fromEpochSeconds(0)
                            .toLocalDateTime(TimeZone.UTC)
                            .date
                    epoch.daysUntil(today)
                }
            val cachedSts = ytMusic.cachedSignatureTimestamp()
            val hadCachedSts = cachedSts != null
            val signatureTimestamp = cachedSts ?: fallbackDailySignatureTimestamp
            // PlayTiming marks: when the player response landed and when the extractor landed,
            // against the start of this resolution, so a slow start can be split into its
            // stages and tiers in both debug and release app logs.
            val resolveStartMs = Clock.System.now().toEpochMilliseconds()
            val hadRecentTransportFailure = NetworkCoordinator.isRecentTransportFailure(resolveStartMs)
            val hasLoginCookie = !noLogIn && !cookie.isNullOrBlank()
            ExtractTiming.consume(videoId)
            ExtractRefusal.consume(videoId)
            var playerResponseMs = 0L
            var extractorMs = 0L
            var stage = "init"
            var playTimingLogged = false
            var altClientTried = false
            var vrTierOverride: String? = null
            var vrFailurePrefix: String? = null
            var directDeferred: Deferred<DirectAudioOutcome>? = null
            var bgWebRemixDeferred: Deferred<PlayerResponse>? = null
            var streamsDeferred: Deferred<List<Pair<Int, String>>>? = null
            val webRemixStatusDeferred = CompletableDeferred<PlayerResponse?>()
            val extractorOfflineDeferred = CompletableDeferred<Unit>()
            try {
                if (!NetworkCoordinator.isOnline || NetworkCoordinator.isRecentOfflineOrDnsError(resolveStartMs)) {
                    throw StreamResolutionException(
                        reason = StreamResolutionException.Reason.NO_NETWORK,
                        message = "Offline/DNS error active before resolving $videoId",
                    )
                }
                // On audio-only tracks, race the anonymous VISIONOS 1.04 fast path alongside
                // WEB_REMIX and delay BravePipe by 700ms (or wake BravePipe immediately if VISIONOS
                // fails earlier). When preferImmediateDirect is enabled, return the standalone
                // VISIONOS response immediately (~280ms) and let WEB_REMIX enrich tracking/loudness
                // in the background.
                val fastPathEligible = !isVideo && videoId !in directTempRejectedIds.value
                val fastPathCooldown = !isVideo && !directAudioFastPath.isAvailable(resolveStartMs)
                val fastFailOnHead403 = fastPathCooldown && hasLoginCookie
                val useDirectFastPath = fastPathEligible && !fastPathCooldown
                val immediateDirectActive = useDirectFastPath && preferImmediateDirect
                directDeferred =
                    if (useDirectFastPath) {
                        CoroutineScope(coroutineContext).async(Dispatchers.IO) {
                            fetchVisionOsAudio(videoId, cpn, preferredAudioLanguage, preferredItag)
                        }
                    } else {
                        null
                    }
                val effectiveBgScope = backgroundScope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO)
                bgWebRemixDeferred =
                    if (immediateDirectActive && sendPlaybackTracking) {
                        effectiveBgScope.async {
                            fetchPlayerResponse(WEB_REMIX, videoId, playlistId, cpn, signatureTimestamp)
                        }.also { deferred ->
                            registerBackgroundJob?.invoke(deferred)
                        }
                    } else {
                        null
                    }
                // The extractor's half of a resolution does not depend on the player response —
                // newPipePlayer only pairs the URLs it produces onto that response — so it starts
                // now and runs alongside the POST below instead of after it. The merge still
                // happens in the old order, with the old fallbacks; only the waiting changed. An
                // extraction that fails degrades to the empty list the serial path would have
                // ended with anyway. The deferred is a child of the caller's job, so cancelling
                // the resolution cancels it too.
                val extractionId = Random.nextLong().let { if (it == 0L) 1L else it }
                streamsDeferred =
                    CoroutineScope(coroutineContext).async(Dispatchers.IO) {
                        if (directDeferred != null) {
                            val earlyDirect =
                                withTimeoutOrNull(VISIONOS_BRAVE_HEDGE_DELAY_MS) {
                                    directDeferred.await()
                                }
                            if (earlyDirect is DirectAudioOutcome.Success) {
                                return@async emptyList()
                            }
                            if (earlyDirect is DirectAudioOutcome.Failure) {
                                if (DirectAudioFastPathState.isBotCheck("LOGIN_REQUIRED", earlyDirect.message) ||
                                    (earlyDirect.reason == "login_required" && StreamHealthRegistry.isBotCheckActive())
                                ) {
                                    return@async emptyList()
                                }
                                if ((earlyDirect.reason == "unplayable" &&
                                        DirectAudioFastPathState.isDefinitiveContentUnavailable("UNPLAYABLE", earlyDirect.message)) ||
                                    (earlyDirect.reason == "login_required" &&
                                        DirectAudioFastPathState.isAgeRestricted("LOGIN_REQUIRED", earlyDirect.message))
                                ) {
                                    val webStatus =
                                        withTimeoutOrNull(DEFINITIVE_WEB_REMIX_WAIT_MS) {
                                            webRemixStatusDeferred.await()
                                        }
                                    if (webStatus != null &&
                                        (
                                            DirectAudioFastPathState.isCombinedContentUnavailable(
                                                visionOsReason = earlyDirect.reason,
                                                visionOsMessage = earlyDirect.message,
                                                webStatus = webStatus.playabilityStatus.status,
                                                webReason = webStatus.playabilityStatus.reason,
                                            ) ||
                                                DirectAudioFastPathState.isCombinedAgeRestricted(
                                                    visionOsReason = earlyDirect.reason,
                                                    visionOsMessage = earlyDirect.message,
                                                    webStatus = webStatus.playabilityStatus.status,
                                                    webReason = webStatus.playabilityStatus.reason,
                                                )
                                        )
                                    ) {
                                        return@async emptyList()
                                    }
                                }
                            }
                        }
                        extractFallbackStreams(
                            videoId = videoId,
                            extractionId = extractionId,
                            requireVideo = isVideo,
                            fastFailOnHead403 = fastFailOnHead403,
                            preferredItag = preferredItag,
                            preferredAudioLanguage = preferredAudioLanguage,
                            cpn = cpn,
                            allowTrackTierSkip = hasLoginCookie,
                        ).also { extracted ->
                            // Complete offline signal ONLY on real offline state or official YouTube DNS error
                            // (never on an isolated pipepipe.dev outage).
                            if (extracted.isEmpty() &&
                                (!NetworkCoordinator.isOnline ||
                                    NetworkCoordinator.isRecentOfflineOrDnsError(Clock.System.now().toEpochMilliseconds()))
                            ) {
                                extractorOfflineDeferred.complete(Unit)
                            }
                        }
                    }

                var streams: List<Pair<Int, String>> = emptyList()
                var response: PlayerResponse? = null
                vrFailurePrefix =
                    when {
                        !fastPathCooldown -> null
                        directAudioFastPath.isBotCheckActive(resolveStartMs) -> "visionos:bot_cooldown"
                        else -> "visionos:cooldown"
                    }
                var immediateFallbackOutcome: DirectAudioOutcome? = null

                if (immediateDirectActive && directDeferred != null) {
                    stage = "visionos_immediate"
                    val directOutcome = directDeferred.await()
                    if (directOutcome is DirectAudioOutcome.Success) {
                        val standalone =
                            DirectAudioFastPathParser.buildStandalonePlayerResponse(
                                videoId = videoId,
                                directResponse = directOutcome.response,
                                preferredAudioLanguage = preferredAudioLanguage,
                                expectedDurationSec = expectedDurationSec,
                            )
                        if (standalone != null) {
                            webRemixStatusDeferred.complete(null)
                            streamsDeferred.cancel()
                            directAudioFastPath.recordServed(videoId)
                            NetworkCoordinator.clearTransportFailure()
                            ExtractSource.record(videoId, "VISIONOS")
                            ExtractTiming.consume(videoId)
                            val elapsedMs = Clock.System.now().toEpochMilliseconds() - resolveStartMs
                            playTimingLogged = true
                            Logger.i(
                                "PlayTiming",
                                "id=$videoId post=${elapsedMs}ms extractor=0ms tier=[visionos:immediate/${directOutcome.elapsedMs}ms/${directOutcome.headLabel}] alt=false total=${elapsedMs}ms",
                            )
                            if (bgWebRemixDeferred != null && onBackgroundTrackingUpdate != null) {
                                val enrichJob =
                                    effectiveBgScope.launch {
                                        val webRes =
                                            try {
                                                bgWebRemixDeferred.await()
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                Logger.w(TAG, "Background WEB_REMIX enrichment failed for $videoId (${e.message})")
                                                return@launch
                                            }
                                        onBackgroundTrackingUpdate(cpn, webRes)
                                    }
                                enrichJob.invokeOnCompletion { cause ->
                                    if (cause != null) bgWebRemixDeferred.cancel()
                                }
                                registerBackgroundJob?.invoke(enrichJob)
                            }
                            val mediaType =
                                com.maxrave.kotlinytmusicscraper.extractor.classifyMediaType(
                                    videoDetails = standalone.videoDetails,
                                    isDirectFastPath = true,
                                    knownMusicVideoType = knownMusicVideoType,
                                )
                            return@runCatching Triple(cpn, standalone, mediaType)
                        } else {
                            // A duration mismatch means the requested videoId itself disagrees with
                            // album/metadata duration (e.g. an OMV music video) — VISIONOS itself is
                            // healthy, so do not put it into global 15-minute cooldown.
                            vrFailurePrefix = "visionos:dur_mismatch/${directOutcome.elapsedMs}ms"
                            immediateFallbackOutcome = directOutcome
                        }
                    } else {
                        if (directOutcome is DirectAudioOutcome.Failure) {
                            vrFailurePrefix = "visionos:${directOutcome.reason}/${directOutcome.elapsedMs}ms"
                        }
                        immediateFallbackOutcome = directOutcome
                    }
                }

                stage = "web_remix_post"
                var tempRes: PlayerResponse =
                    try {
                        (
                            if (bgWebRemixDeferred != null) {
                                bgWebRemixDeferred.await()
                            } else {
                                fetchPlayerResponse(
                                    WEB_REMIX,
                                    videoId,
                                    playlistId,
                                    cpn,
                                    signatureTimestamp,
                                    timeoutMs = PLAYER_REQUEST_TIMEOUT_MS,
                                )
                            }
                        ).also { webRemixStatusDeferred.complete(it) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        webRemixStatusDeferred.complete(null)
                        val catchNowMs = Clock.System.now().toEpochMilliseconds()
                        val isOfflineErr = DirectAudioFastPathState.isOfflineNetworkError(e)
                        if (isOfflineErr) {
                            NetworkCoordinator.recordOfflineOrDnsError(
                                nowMs = catchNowMs,
                                error = e,
                                knownOfficialYouTubeHost = true,
                            )
                        }
                        val isTransientErr = DirectAudioFastPathState.isTransientNetworkError(e)
                        if (isTransientErr) {
                            NetworkCoordinator.recordTransportFailure(catchNowMs)
                            NetworkCoordinator.evictAllPools()
                        }
                        val shouldSkipAndroidFallback =
                            isOfflineErr ||
                                !NetworkCoordinator.isOnline ||
                                NetworkCoordinator.isRecentOfflineOrDnsError(catchNowMs) ||
                                extractorOfflineDeferred.isCompleted ||
                                (isTransientErr && hadRecentTransportFailure)
                        if (shouldSkipAndroidFallback) {
                            Logger.d(
                                TAG,
                                "WEB_REMIX player request offline/blackhole for $videoId (${e.message}); skipping ANDROID fallback",
                            )
                            directDeferred?.cancel()
                            bgWebRemixDeferred?.cancel()
                            streamsDeferred.cancel()
                            throw StreamResolutionException(
                                reason = StreamResolutionException.Reason.NO_NETWORK,
                                message = "Offline/network failure resolving $videoId: ${e.message}",
                                cause = e,
                            )
                        }
                        // The WEB_REMIX request itself failed (an HTTP error status, or no answer
                        // at all). One attempt with the ANDROID client before giving up: a refusal
                        // aimed at the web client does not necessarily apply to it, and the extra
                        // request is also the pause a 429 asks for — the recovery layers above
                        // would otherwise repeat this same call unchanged.
                        altClientTried = true
                        stage = "android_post"
                        Logger.w(
                            TAG,
                            "WEB_REMIX player request failed for $videoId (${e.message}); trying the ANDROID client",
                        )
                        try {
                            fetchPlayerResponse(
                                ANDROID,
                                videoId,
                                playlistId,
                                cpn,
                                signatureTimestamp,
                                timeoutMs = FALLBACK_PLAYER_REQUEST_TIMEOUT_MS,
                            )
                        } catch (altError: CancellationException) {
                            throw altError
                        } catch (altError: Exception) {
                            directDeferred?.cancel()
                            bgWebRemixDeferred?.cancel()
                            streamsDeferred.cancel()
                            throw playerRequestFailure(videoId, altError)
                        }
                    }

            playerResponseMs = Clock.System.now().toEpochMilliseconds() - resolveStartMs

            // A live broadcast has no fixed-length formats to decode: it plays from one HLS
            // playlist. videoDetails is present even on a response this client was refused, so the
            // check comes before anything that requires an OK status.
            if (tempRes.videoDetails?.isLive == true) {
                // The parallel extraction above is useless to a live broadcast; drop it.
                directDeferred?.cancel()
                streamsDeferred.cancel()
                // tempRes carries an hlsManifestUrl of its own, and it is deliberately not used: the
                // web clients' live playlists load, but every segment is refused with 403.
                val liveHlsUrl =
                    liveStreamHlsUrl(videoId)
                        ?: ytMusic.getLiveHlsUrl(videoId)
                        ?: throw RuntimeException("No live HLS URL found for $videoId")
                playTimingLogged = true
                Logger.i(
                    "PlayTiming",
                    "id=$videoId live post=${playerResponseMs}ms total=${Clock.System.now().toEpochMilliseconds() - resolveStartMs}ms",
                )
                return@runCatching Triple(cpn, tempRes.asLiveStream(liveHlsUrl), MediaType.Video)
            }

            val earlyOrCombinedDirect =
                immediateFallbackOutcome
                    ?: directDeferred?.let { deferred ->
                        if (deferred.isCompleted) {
                            deferred.await()
                        } else if (tempRes.playabilityStatus.status != "OK") {
                            withTimeoutOrNull(400L) { deferred.await() }
                        } else {
                            null
                        }
                    }
            if (earlyOrCombinedDirect is DirectAudioOutcome.Failure && immediateFallbackOutcome == null) {
                vrFailurePrefix = "visionos:${earlyOrCombinedDirect.reason}/${earlyOrCombinedDirect.elapsedMs}ms"
            }

            val combinedUnavailable =
                DirectAudioFastPathState.isCombinedContentUnavailable(
                    visionOsReason = (earlyOrCombinedDirect as? DirectAudioOutcome.Failure)?.reason,
                    visionOsMessage = (earlyOrCombinedDirect as? DirectAudioOutcome.Failure)?.message,
                    webStatus = tempRes.playabilityStatus.status,
                    webReason = tempRes.playabilityStatus.reason,
                )
            val combinedAgeRestricted =
                DirectAudioFastPathState.isCombinedAgeRestricted(
                    visionOsReason = (earlyOrCombinedDirect as? DirectAudioOutcome.Failure)?.reason,
                    visionOsMessage = (earlyOrCombinedDirect as? DirectAudioOutcome.Failure)?.message,
                    webStatus = tempRes.playabilityStatus.status,
                    webReason = tempRes.playabilityStatus.reason,
                )
            if (combinedUnavailable || combinedAgeRestricted) {
                val directConfirmedOrSkipped =
                    combinedAgeRestricted ||
                        earlyOrCombinedDirect == null ||
                        (earlyOrCombinedDirect is DirectAudioOutcome.Failure && earlyOrCombinedDirect.reason == "unplayable")
                if (directConfirmedOrSkipped) {
                    directDeferred?.cancel()
                    streamsDeferred.cancel()
                    StreamHealthRegistry.markDefinitiveUnavailable(videoId, Clock.System.now().toEpochMilliseconds())
                    val tierSummary =
                        vrFailurePrefix
                            ?: if (combinedAgeRestricted) "visionos:age_restricted" else "visionos:unplayable"
                    playTimingLogged = true
                    Logger.w(
                        "PlayTiming",
                        "id=$videoId fail post=${playerResponseMs}ms extractor=0ms tier=[$tierSummary] web=${tempRes.playabilityStatus.status} alt=$altClientTried total=${Clock.System.now().toEpochMilliseconds() - resolveStartMs}ms",
                    )
                    throw noStreamFailure(videoId, tempRes, extractorProducedStreams = false)
                }
            }

            stage = "extractors"
            if (immediateFallbackOutcome != null) {
                streams = streamsDeferred.await()
                if (streams.isEmpty() && immediateFallbackOutcome is DirectAudioOutcome.Success) {
                    streams =
                        extractFallbackStreams(
                            videoId = videoId,
                            extractionId = extractionId,
                            requireVideo = isVideo,
                            fastFailOnHead403 = fastFailOnHead403,
                            preferredItag = preferredItag,
                            preferredAudioLanguage = preferredAudioLanguage,
                            cpn = cpn,
                            allowTrackTierSkip = hasLoginCookie,
                        )
                }
            } else if (directDeferred != null) {
                val directOutcome =
                    if (directDeferred.isCompleted) {
                        directDeferred.await()
                    } else {
                        select<DirectAudioOutcome?> {
                            directDeferred.onAwait { it }
                            streamsDeferred.onAwait { readyStreams ->
                                if (readyStreams.isNotEmpty()) {
                                    streams = readyStreams
                                    null
                                } else {
                                    directDeferred.await()
                                }
                            }
                        }
                    }
                if (directOutcome is DirectAudioOutcome.Success) {
                    val merged =
                        DirectAudioFastPathParser.mergeDirectAudioUrls(
                            baseResponse = tempRes,
                            directResponse = directOutcome.response,
                            preferredAudioLanguage = preferredAudioLanguage,
                            expectedDurationSec = expectedDurationSec,
                        )
                    if (merged != null) {
                        streamsDeferred.cancel()
                        directAudioFastPath.recordServed(videoId)
                        ExtractSource.record(videoId, "VISIONOS")
                        ExtractTiming.consume(videoId)
                        vrTierOverride = "visionos:ok/${directOutcome.elapsedMs}ms/${directOutcome.headLabel}"
                        response = merged
                    } else {
                        vrFailurePrefix = "visionos:dur_mismatch/${directOutcome.elapsedMs}ms"
                        streams = streamsDeferred.await()
                        if (streams.isEmpty()) {
                            streams =
                                extractFallbackStreams(
                                    videoId = videoId,
                                    extractionId = extractionId,
                                    requireVideo = isVideo,
                                    fastFailOnHead403 = fastFailOnHead403,
                                    preferredItag = preferredItag,
                                    preferredAudioLanguage = preferredAudioLanguage,
                                    cpn = cpn,
                                    allowTrackTierSkip = hasLoginCookie,
                                )
                        }
                    }
                } else if (directOutcome is DirectAudioOutcome.Failure) {
                    vrFailurePrefix = "visionos:${directOutcome.reason}/${directOutcome.elapsedMs}ms"
                    streams = streamsDeferred.await()
                } else {
                    directDeferred.cancel()
                }
            } else {
                streams = streamsDeferred.await()
            }

            extractorMs = Clock.System.now().toEpochMilliseconds() - resolveStartMs
            val extractorContentRefusal = ExtractRefusal.consume(videoId)
            if (response == null) {
                response = newPipePlayer(videoId, tempRes, preferredAudioLanguage, streams)
            }
            // The retries below pair the extractor's URLs onto another response, so they
            // only make sense when the extractor produced URLs at all.
            var altRes: PlayerResponse? = null
            var confirmedAuthenticatedLoginRefusal: PlayerResponse? = null
            var botCheckDetected =
                DirectAudioFastPathState.isBotCheck(
                    tempRes.playabilityStatus.status,
                    tempRes.playabilityStatus.reason,
                ) ||
                    (
                        earlyOrCombinedDirect is DirectAudioOutcome.Failure &&
                            (
                                DirectAudioFastPathState.isBotCheck("LOGIN_REQUIRED", earlyOrCombinedDirect.message) ||
                                    (earlyOrCombinedDirect.reason == "login_required" && StreamHealthRegistry.isBotCheckActive())
                            )
                    )
            val webPlayableOk = tempRes.playabilityStatus.status == "OK"
            if (response == null &&
                streams.isEmpty() &&
                extractorContentRefusal != null &&
                !botCheckDetected &&
                !webPlayableOk
            ) {
                StreamHealthRegistry.markDefinitiveUnavailable(videoId, Clock.System.now().toEpochMilliseconds())
                val extractorTier = ExtractTiming.consume(videoId)
                val tierSummary =
                    vrTierOverride
                        ?: listOfNotNull(vrFailurePrefix, extractorTier)
                            .joinToString(" -> ")
                            .ifEmpty { "none" }
                playTimingLogged = true
                Logger.w(
                    "PlayTiming",
                    "id=$videoId fail post=${playerResponseMs}ms extractor=${extractorMs}ms tier=[$tierSummary] web=${tempRes.playabilityStatus.status} alt=false total=${Clock.System.now().toEpochMilliseconds() - resolveStartMs}ms",
                )
                throw noStreamFailure(
                    videoId = videoId,
                    tempRes = tempRes,
                    extractorProducedStreams = false,
                    botCheckDetected = false,
                    extractorContentRefusal = extractorContentRefusal,
                )
            }
            if (response == null && streams.isEmpty()) {
                fun firstDirectAudioFormat(res: PlayerResponse): PlayerResponse.StreamingData.Format? {
                    val audioFormats =
                        res.streamingData
                            ?.adaptiveFormats
                            ?.filter { it.isAudio && !it.url.isNullOrEmpty() }
                            .orEmpty()
                    if (audioFormats.isNotEmpty()) {
                        val nonDrc = audioFormats.filterNot { it.isDrc == true }
                        val pool = nonDrc.ifEmpty { audioFormats }
                        if (preferredItag != null) {
                            pool.firstOrNull { it.itag == preferredItag }?.let { return it }
                            com.maxrave.common.ITAG.highQualityTwinOf(preferredItag)?.let { twin ->
                                pool.firstOrNull { it.itag == twin }?.let { return it }
                            }
                        }
                        com.maxrave.common.ITAG.AUDIO_PROBE_ORDER.firstNotNullOfOrNull { target ->
                            pool.firstOrNull { it.itag == target }
                        }?.let { return it }
                        return pool.firstOrNull()
                    }
                    return res.streamingData
                        ?.formats
                        ?.firstOrNull { !it.url.isNullOrEmpty() }
                }

                fun firstDirectAudioUrl(res: PlayerResponse): String? = firstDirectAudioFormat(res)?.url

                suspend fun resolveDirectOrDeciphered(
                    candidate: PlayerResponse,
                    clientLabel: String,
                    allowDirectNDecode: Boolean = false,
                    stsUsed: Int = signatureTimestamp,
                    requireVerifiedProbe: Boolean = false,
                ): PlayerResponse? {
                    if (candidate.playabilityStatus.status != "OK") return null
                    val hasDirectUrl = firstDirectAudioUrl(candidate) != null
                    val deciphered =
                        if (!hasDirectUrl || allowDirectNDecode) {
                            applyDecodedCiphersToPlayerResponse(candidate) { signatures, nParams ->
                                ytMusic.decodeSignatureCiphers(signatures, nParams)
                            }?.also {
                                Logger.d(
                                    TAG,
                                    if (hasDirectUrl) {
                                        "Deciphered local n-parameter formats from $clientLabel for $videoId"
                                    } else {
                                        "Deciphered local signatureCipher formats from $clientLabel for $videoId"
                                    },
                                )
                            }
                        } else {
                            null
                        }
                    val nDecoded = deciphered != null
                    val resolved = deciphered ?: if (hasDirectUrl) candidate else null
                    resolved ?: return null
                    val sampleFormat = firstDirectAudioFormat(resolved)
                    val sample = sampleFormat?.url ?: return null
                    val effectiveSample =
                        if (cpn.isNotBlank() && !sample.contains("cpn=")) {
                            "$sample&cpn=$cpn"
                        } else {
                            sample
                        }
                    return when (val probe = ytMusic.probeStreamUrl(effectiveSample)) {
                        StreamProbeResult.Reachable -> resolved
                        is StreamProbeResult.TransportError -> {
                            if (requireVerifiedProbe) {
                                Logger.w(
                                    TAG,
                                    "$clientLabel direct HEAD probe errored (${probe.reason}) for $videoId; rejecting unverified fallback",
                                )
                                null
                            } else {
                                Logger.d(
                                    TAG,
                                    "$clientLabel direct HEAD probe errored (${probe.reason}) for $videoId; allowing stream",
                                )
                                resolved
                            }
                        }
                        is StreamProbeResult.Rejected -> {
                            Logger.w(
                                TAG,
                                "$clientLabel direct URL rejected (HTTP ${probe.httpCode}) for $videoId " +
                                    "(nDecoded=$nDecoded sts=$stsUsed itag=${sampleFormat.itag}); trying alternate clients",
                            )
                            null
                        }
                        StreamProbeResult.Cancelled -> null
                    }
                }

                val directRejected = videoId in directTempRejectedIds.value
                stage = "direct_web_remix"
                var fallbackSignatureTimestamp: Int? = null
                var stsRetriedBeforeTemp = false
                var directFromTemp: PlayerResponse? = null
                if (!directRejected && !hadCachedSts && webPlayableOk && hasLoginCookie) {
                    val realSts =
                        withTimeoutOrNull(3_500L) {
                            ytMusic.currentSignatureTimestamp()
                        }?.also {
                            fallbackSignatureTimestamp = it
                        }
                    if (realSts != null && realSts != signatureTimestamp) {
                        stsRetriedBeforeTemp = true
                        stage = "direct_web_remix_sts_retry"
                        val retriedTemp =
                            try {
                                fetchPlayerResponse(
                                    WEB_REMIX,
                                    videoId,
                                    playlistId,
                                    cpn,
                                    realSts,
                                    setLogin = true,
                                    timeoutMs = FALLBACK_PLAYER_REQUEST_TIMEOUT_MS,
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Logger.w(TAG, "WEB_REMIX sts retry failed for $videoId (${summarizeDirectFallbackError(e)})")
                                null
                            }
                        if (retriedTemp != null && retriedTemp.playabilityStatus.status == "OK") {
                            directFromTemp =
                                resolveDirectOrDeciphered(
                                    retriedTemp,
                                    "WEB_REMIX(sts=$realSts)",
                                    allowDirectNDecode = true,
                                    stsUsed = realSts,
                                )?.also {
                                    Logger.i(TAG, "WEB_REMIX(sts=$realSts) resolved $videoId")
                                }
                        }
                    }
                }
                if (directFromTemp == null && !directRejected) {
                    directFromTemp =
                        resolveDirectOrDeciphered(
                            tempRes,
                            "WEB_REMIX",
                            allowDirectNDecode = true,
                            stsUsed = signatureTimestamp,
                        )
                }
                if (directFromTemp == null && !stsRetriedBeforeTemp && !directRejected && webPlayableOk && hasLoginCookie) {
                    val realSts =
                        fallbackSignatureTimestamp
                            ?: withTimeoutOrNull(3_500L) {
                                ytMusic.currentSignatureTimestamp()
                            }?.also {
                                fallbackSignatureTimestamp = it
                            }
                    if (realSts != null && realSts != signatureTimestamp) {
                        stage = "direct_web_remix_sts_retry"
                        val retriedTemp =
                            try {
                                fetchPlayerResponse(
                                    WEB_REMIX,
                                    videoId,
                                    playlistId,
                                    cpn,
                                    realSts,
                                    setLogin = true,
                                    timeoutMs = FALLBACK_PLAYER_REQUEST_TIMEOUT_MS,
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Logger.w(TAG, "WEB_REMIX sts retry failed for $videoId (${summarizeDirectFallbackError(e)})")
                                null
                            }
                        if (retriedTemp != null && retriedTemp.playabilityStatus.status == "OK") {
                            directFromTemp =
                                resolveDirectOrDeciphered(
                                    retriedTemp,
                                    "WEB_REMIX(sts=$realSts)",
                                    allowDirectNDecode = true,
                                    stsUsed = realSts,
                                )?.also {
                                    Logger.i(TAG, "WEB_REMIX(sts=$realSts) resolved $videoId")
                                }
                        }
                    }
                }
                if (directFromTemp != null) {
                    response = directFromTemp
                } else {
                    // Cascade through valid fallback clients without web PO tokens or invalid
                    // mobile+cookie combinations (including Made-for-Kids, Uploads, and LOGIN_REQUIRED
                    // tracks where anonymous web/VISIONOS extractors fail).
                    val visionOsLoginRequired =
                        earlyOrCombinedDirect is DirectAudioOutcome.Failure &&
                            earlyOrCombinedDirect.reason == "login_required"
                    val fallbackClients =
                        buildDirectFallbackClients(
                            altClientTried = altClientTried,
                            hasLoginCookie = hasLoginCookie,
                            skipAnonymous = botCheckDetected || visionOsLoginRequired,
                        )
                    val fallbackStartedMs = Clock.System.now().toEpochMilliseconds()
                    var consecutiveTransportErrors = 0
                    for ((client, withLogin) in fallbackClients) {
                        val loopNowMs = Clock.System.now().toEpochMilliseconds()
                        if (loopNowMs - fallbackStartedMs >= DIRECT_FALLBACK_BUDGET_MS) {
                            Logger.w(TAG, "Direct fallback budget (${DIRECT_FALLBACK_BUDGET_MS}ms) exhausted for $videoId")
                            break
                        }
                        if (directFallbackClientHealth.isClientBlocked(client.clientName, videoId, loopNowMs)) {
                            Logger.d(TAG, "${client.clientName} direct fallback skipped for $videoId (recent rejection/cooldown)")
                            continue
                        }
                        altClientTried = true
                        stage = "direct_fallback:${client.clientName}"
                        var transportFailure = false
                        var offlineFailure = false
                        val needsSignatureTimestamp =
                            client == WEB_EMBEDDED ||
                                client == WEB_CREATOR ||
                                client == TVHTML5 ||
                                client == TVHTML5_SIMPLY
                        val requestSignatureTimestamp =
                            if (needsSignatureTimestamp) {
                                fallbackSignatureTimestamp
                                    ?: (ytMusic.currentSignatureTimestamp() ?: signatureTimestamp).also {
                                        fallbackSignatureTimestamp = it
                                    }
                            } else {
                                signatureTimestamp
                            }
                        val candidate =
                            try {
                                fetchPlayerResponse(
                                    client,
                                    videoId,
                                    playlistId,
                                    cpn,
                                    requestSignatureTimestamp,
                                    setLogin = withLogin,
                                    timeoutMs = FALLBACK_PLAYER_REQUEST_TIMEOUT_MS,
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Logger.w(
                                    TAG,
                                    "${client.clientName} direct fallback request failed for $videoId (${summarizeDirectFallbackError(e)})",
                                )
                                offlineFailure = DirectAudioFastPathState.isOfflineNetworkError(e)
                                if (offlineFailure) {
                                    NetworkCoordinator.recordOfflineOrDnsError(
                                        nowMs = Clock.System.now().toEpochMilliseconds(),
                                        error = e,
                                        knownOfficialYouTubeHost = true,
                                    )
                                }
                                transportFailure = DirectAudioFastPathState.isTransientNetworkError(e)
                                null
                            }
                        if (offlineFailure) {
                            Logger.d(TAG, "Stopping direct fallback loop for $videoId while offline")
                            break
                        }
                        if (candidate == null && transportFailure) {
                            NetworkCoordinator.recordTransportFailure(Clock.System.now().toEpochMilliseconds())
                            NetworkCoordinator.evictAllPools()
                            consecutiveTransportErrors++
                            if (consecutiveTransportErrors >= 2) {
                                Logger.w(
                                    TAG,
                                    "Stopping direct fallback loop for $videoId after $consecutiveTransportErrors transport timeouts",
                                )
                                break
                            }
                        } else if (candidate != null) {
                            consecutiveTransportErrors = 0
                            if (altRes == null ||
                                candidate.playabilityStatus.status == "OK" ||
                                (candidate.playabilityStatus.status != "ERROR" && altRes.playabilityStatus.status == "ERROR")
                            ) {
                                altRes = candidate
                            }
                            if (candidate.playabilityStatus.status == "OK") {
                                val resolved =
                                    resolveDirectOrDeciphered(
                                        candidate,
                                        client.clientName,
                                        allowDirectNDecode = needsSignatureTimestamp,
                                        stsUsed = requestSignatureTimestamp,
                                        requireVerifiedProbe = client == WEB_CREATOR && botCheckDetected,
                                    )
                                if (resolved != null) {
                                    directFallbackClientHealth.recordServed(videoId, client.clientName)
                                    Logger.i(TAG, "${client.clientName} direct fallback resolved $videoId")
                                    response = resolved.copy(playbackTracking = tempRes.playbackTracking)
                                    break
                                } else {
                                    Logger.w(TAG, "${client.clientName} direct URL unusable for $videoId")
                                }
                            } else {
                                if (DirectAudioFastPathState.isBotCheck(
                                        candidate.playabilityStatus.status,
                                        candidate.playabilityStatus.reason,
                                    )
                                ) {
                                    botCheckDetected = true
                                    StreamHealthRegistry.markBotCheck(Clock.System.now().toEpochMilliseconds())
                                } else if (!webPlayableOk &&
                                    withLogin &&
                                    hasLoginCookie &&
                                    DirectAudioFastPathState.isAuthenticatedPermanentLoginRefusal(
                                        candidate.playabilityStatus.status,
                                        candidate.playabilityStatus.reason,
                                    )
                                ) {
                                    confirmedAuthenticatedLoginRefusal = candidate
                                }
                                Logger.w(
                                    TAG,
                                    "${client.clientName} direct fallback refused $videoId " +
                                        "(${candidate.playabilityStatus.status}: ${candidate.playabilityStatus.reason.orEmpty()})",
                                )
                            }
                        }
                    }
                    if (response == null &&
                        hasLoginCookie &&
                        (confirmedAuthenticatedLoginRefusal ?: altRes ?: tempRes).playabilityStatus.status == "LOGIN_REQUIRED"
                    ) {
                        Logger.w(
                            TAG,
                            "Authenticated session could not unlock $videoId (LOGIN_REQUIRED); track restricted or YouTube Music login expired",
                        )
                    }
                }
            } else if (response == null && streams.isNotEmpty()) {
                if (!altClientTried) {
                    // The first pairing produced nothing: either WEB_REMIX refused this
                    // track (bot check, region, age gate), so newPipePlayer never paired
                    // at all, or it paired zero formats because none of this response's
                    // itags matched the extractor's URLs. One attempt with the ANDROID
                    // client's response: the extractor pairs its own URLs onto whichever
                    // response it is given, other clients are often not refused, and a
                    // different response carries a different format list that may match
                    // where this one did not. The refused response keeps supplying the
                    // playback tracking.
                    altClientTried = true
                    stage = "pair_android"
                    altRes =
                        try {
                            fetchPlayerResponse(
                                ANDROID,
                                videoId,
                                playlistId,
                                cpn,
                                signatureTimestamp,
                                timeoutMs = FALLBACK_PLAYER_REQUEST_TIMEOUT_MS,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Logger.w(TAG, "ANDROID player request failed for $videoId (${e.message})")
                            null
                        }
                    if (altRes != null && altRes.playabilityStatus.status == "OK") {
                        response =
                            newPipePlayer(
                                videoId,
                                altRes.copy(playbackTracking = tempRes.playbackTracking),
                                preferredAudioLanguage,
                                streams,
                            )
                    }
                }
                // Forcing only changes anything when the response was actually refused:
                // pairing an OK response again with the same URLs would fail the same way.
                if (response == null && (altRes ?: tempRes).playabilityStatus.status != "OK") {
                    // Last resort: every client response was refused, yet the extractor
                    // produced URLs. The anonymous ones (VISIONOS) do not depend on this
                    // session's playability verdict, and a refusal aimed at the logged-in
                    // clients does not necessarily apply to them — the pattern of issue
                    // #2861, where exactly those URLs were being thrown away here. Pair
                    // over the refused response with the status forced to OK, the same
                    // trick asLiveStream uses for live broadcasts, and let the player's
                    // own load decide: a URL that turns out dead surfaces as a load
                    // error, which the recovery layers already answer by dropping the
                    // stored format and re-resolving.
                    val refused = (altRes ?: tempRes).copy(playbackTracking = tempRes.playbackTracking)
                    Logger.w(
                        TAG,
                        "Pairing extractor URLs over the refused response for $videoId " +
                            "(status=${refused.playabilityStatus.status}) as a last resort",
                    )
                    response =
                        newPipePlayer(
                            videoId,
                            refused.copy(
                                playabilityStatus =
                                    refused.playabilityStatus.copy(status = "OK", reason = null),
                            ),
                            preferredAudioLanguage,
                            streams,
                        )
                }
            }
            if (response != null) {
                decodedSigResponse = response
                NetworkCoordinator.clearTransportFailure()
                Logger.d(TAG, "YouTube Player found URL")
            } else {
                Logger.d(TAG, "YouTube Player no URL found")
            }
            val extractorTier = ExtractTiming.consume(videoId)
            val tierSummary =
                vrTierOverride
                    ?: listOfNotNull(vrFailurePrefix, extractorTier)
                        .joinToString(" -> ")
                        .ifEmpty { "none" }
            if (decodedSigResponse == null) {
                val confirmedPermanentLoginRefusal =
                    confirmedAuthenticatedLoginRefusal?.takeIf { !webPlayableOk && !botCheckDetected }
                val finalResponse =
                    confirmedPermanentLoginRefusal
                        ?: if (webPlayableOk) tempRes else (altRes ?: tempRes)
                val canMarkDefinitive = !webPlayableOk
                if (canMarkDefinitive && confirmedPermanentLoginRefusal != null) {
                    StreamHealthRegistry.markDefinitiveUnavailable(videoId, Clock.System.now().toEpochMilliseconds())
                } else if (canMarkDefinitive &&
                    DirectAudioFastPathState.isCombinedContentUnavailable(
                        visionOsReason = (earlyOrCombinedDirect as? DirectAudioOutcome.Failure)?.reason,
                        visionOsMessage = (earlyOrCombinedDirect as? DirectAudioOutcome.Failure)?.message,
                        webStatus = finalResponse.playabilityStatus.status,
                        webReason = finalResponse.playabilityStatus.reason,
                    )
                ) {
                    StreamHealthRegistry.markDefinitiveUnavailable(videoId, Clock.System.now().toEpochMilliseconds())
                }
                playTimingLogged = true
                Logger.w(
                    "PlayTiming",
                    "id=$videoId fail post=${playerResponseMs}ms extractor=${extractorMs}ms tier=[$tierSummary] web=${finalResponse.playabilityStatus.status} alt=$altClientTried total=${Clock.System.now().toEpochMilliseconds() - resolveStartMs}ms",
                )
                throw noStreamFailure(
                    videoId = videoId,
                    tempRes = finalResponse,
                    extractorProducedStreams = if (webPlayableOk) false else streams.isNotEmpty(),
                    botCheckDetected = botCheckDetected,
                    extractorContentRefusal = if (webPlayableOk) null else extractorContentRefusal,
                )
            }
            stage = "done"
            playTimingLogged = true
            Logger.i(
                "PlayTiming",
                "id=$videoId post=${playerResponseMs}ms extractor=${extractorMs}ms tier=[$tierSummary] alt=$altClientTried total=${Clock.System.now().toEpochMilliseconds() - resolveStartMs}ms",
            )
            val thumbnails =
                com.maxrave.kotlinytmusicscraper.extractor.classifyMediaType(
                    videoDetails = decodedSigResponse.videoDetails,
                    isDirectFastPath = false,
                    knownMusicVideoType = knownMusicVideoType,
                )
            Triple(
                cpn,
                decodedSigResponse.copy(
                    videoDetails = decodedSigResponse.videoDetails?.copy(),
                    playbackTracking = decodedSigResponse.playbackTracking,
                ),
                thumbnails,
            )
            } catch (e: CancellationException) {
                webRemixStatusDeferred.complete(null)
                directDeferred?.cancel()
                bgWebRemixDeferred?.cancel()
                streamsDeferred?.cancel()
                if (!playTimingLogged) {
                    playTimingLogged = true
                    val extractorTier = ExtractTiming.consume(videoId)
                    val tierSummary =
                        vrTierOverride
                            ?: listOfNotNull(vrFailurePrefix, extractorTier)
                                .joinToString(" -> ")
                                .ifEmpty { "none" }
                    val elapsedMs = Clock.System.now().toEpochMilliseconds() - resolveStartMs
                    Logger.w(
                        "PlayTiming",
                        "id=$videoId cancelled stage=$stage post=${playerResponseMs}ms extractor=${extractorMs}ms tier=[$tierSummary] alt=$altClientTried total=${elapsedMs}ms",
                    )
                }
                throw e
            }
        }

    suspend fun updateWatchTime(
        watchtimeUrl: String,
        watchtimeList: ArrayList<Float>,
        cpn: String,
        playlistId: String?,
    ): Result<Int> =
        runCatching {
            val et = watchtimeList.takeLast(2).joinToString(",")
            val watchtime = watchtimeList.dropLast(1).takeLast(2).joinToString(",")
            ytMusic.initPlayback(watchtimeUrl, cpn, mapOf("st" to watchtime, "et" to et), playlistId).status.value.let { status ->
                if (status == 204) {
                    Logger.d(TAG, "watchtime done")
                }
                return@runCatching status
            }
        }

    suspend fun updateWatchTimeFull(
        watchtimeUrl: String,
        cpn: String,
        playlistId: String?,
    ): Result<Int> =
        runCatching {
            val regex = Regex("len=([^&]+)")
            val length =
                regex
                    .find(watchtimeUrl)
                    ?.groupValues
                    ?.firstOrNull()
                    ?.drop(4) ?: "0"
            Logger.d(TAG, length)
            ytMusic.initPlayback(watchtimeUrl, cpn, mapOf("st" to length, "et" to length), playlistId).status.value.let { status ->
                if (status == 204) {
                    Logger.d(TAG, "watchtime full done")
                }
                return@runCatching status
            }
        }

    /**
     * @return [Pair<Int, Float>]
     * Int: status code
     * Float: second watchtime
     * First watchtime is 5.54
     */
    suspend fun initPlayback(
        playbackUrl: String,
        atrUrl: String,
        watchtimeUrl: String,
        cpn: String,
        playlistId: String?,
    ): Result<Pair<Int, Float>> {
        Logger.d(TAG, "playbackUrl $playbackUrl")
        Logger.d(TAG, "atrUrl $atrUrl")
        Logger.d(TAG, "watchtimeUrl $watchtimeUrl")
        return runCatching {
            ytMusic.initPlayback(playbackUrl, cpn, null, playlistId).status.value.let { status ->
                if (status == 204) {
                    Logger.d(TAG, "playback done")
                    ytMusic.initPlayback(watchtimeUrl, cpn, mapOf("st" to "0", "et" to "5.54"), playlistId).status.value.let { firstWatchTime ->
                        if (firstWatchTime == 204) {
                            Logger.d(TAG, "first watchtime done")
                            delay(5000)
                            ytMusic.atr(atrUrl, cpn, null, playlistId).status.value.let { atr ->
                                if (atr == 204) {
                                    Logger.d(TAG, "atr done")
                                    delay(500)
                                    val secondWatchTime = (round(Random.nextFloat() * 100.0) / 100.0).toFloat() + 12f
                                    ytMusic
                                        .initPlayback(
                                            watchtimeUrl,
                                            cpn,
                                            mapOf<String, String>("st" to "0,5.54", "et" to "5.54,$secondWatchTime"),
                                            playlistId,
                                        ).status.value
                                        .let { watchtime ->
                                            if (watchtime == 204) {
                                                Logger.d(TAG, "watchtime done")
                                                return@runCatching Pair(watchtime, secondWatchTime)
                                            } else {
                                                return@runCatching Pair(watchtime, secondWatchTime)
                                            }
                                        }
                                } else {
                                    return@runCatching Pair(atr, 0f)
                                }
                            }
                        } else {
                            return@runCatching Pair(firstWatchTime, 0f)
                        }
                    }
                } else {
                    return@runCatching Pair(status, 0f)
                }
            }
        }
    }

    suspend fun nextYouTubePlaylists(continuation: String): Result<Pair<List<MusicTwoRowItemRenderer>, String?>> =
        runCatching {
            val res =
                ytMusic
                    .nextCtoken(
                        WEB_REMIX,
                        continuation,
                    )
            Logger.d(TAG, "Next Playlists ${res.bodyAsText()}")
            val response = res.body<BrowseResponse>()
            Pair(
                response
                    .continuationContents
                    ?.gridContinuation
                    ?.items
                    ?.mapNotNull { it.musicTwoRowItemRenderer } ?: emptyList(),
                response.continuationContents
                    ?.gridContinuation
                    ?.continuations
                    ?.getContinuation(),
            )
        }

    suspend fun next(
        endpoint: WatchEndpoint,
        continuation: String? = null,
        noLogin: Boolean = false,
    ): Result<NextResult> =
        runCatching {
            val response =
                ytMusic
                    .next(
                        WEB_REMIX,
                        endpoint.videoId,
                        endpoint.playlistId,
                        endpoint.playlistSetVideoId,
                        endpoint.index,
                        endpoint.params,
                        continuation,
                        noLogin = noLogin,
                    ).body<NextResponse>()
            val playlistPanelRenderer =
                response.continuationContents?.playlistPanelContinuation
                    ?: response.contents.singleColumnMusicWatchNextResultsRenderer
                        ?.tabbedRenderer
                        ?.watchNextTabbedResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.musicQueueRenderer
                        ?.content
                        ?.playlistPanelRenderer
            if (playlistPanelRenderer != null) {
                // load automix items
                if (playlistPanelRenderer.contents
                        .lastOrNull()
                        ?.automixPreviewVideoRenderer
                        ?.content
                        ?.automixPlaylistVideoRenderer
                        ?.navigationEndpoint
                        ?.watchPlaylistEndpoint !=
                    null
                ) {
                    return@runCatching next(
                        playlistPanelRenderer.contents
                            .lastOrNull()
                            ?.automixPreviewVideoRenderer
                            ?.content
                            ?.automixPlaylistVideoRenderer
                            ?.navigationEndpoint
                            ?.watchPlaylistEndpoint!!,
                        noLogin = noLogin,
                    ).getOrThrow()
                        .let { result ->
                            result.copy(
                                title = playlistPanelRenderer.title,
                                items =
                                    playlistPanelRenderer.contents.mapNotNull(NextPage::fromPlaylistPanelContent) +
                                        result.items,
                                lyricsEndpoint =
                                    response.contents.singleColumnMusicWatchNextResultsRenderer
                                        ?.tabbedRenderer
                                        ?.watchNextTabbedResultsRenderer
                                        ?.tabs
                                        ?.getOrNull(
                                            1,
                                        )?.tabRenderer
                                        ?.endpoint
                                        ?.browseEndpoint,
                                relatedEndpoint =
                                    response.contents.singleColumnMusicWatchNextResultsRenderer
                                        ?.tabbedRenderer
                                        ?.watchNextTabbedResultsRenderer
                                        ?.tabs
                                        ?.getOrNull(
                                            2,
                                        )?.tabRenderer
                                        ?.endpoint
                                        ?.browseEndpoint,
                                currentIndex = playlistPanelRenderer.currentIndex,
                                endpoint =
                                    playlistPanelRenderer.contents
                                        .lastOrNull()
                                        ?.automixPreviewVideoRenderer
                                        ?.content
                                        ?.automixPlaylistVideoRenderer
                                        ?.navigationEndpoint
                                        ?.watchPlaylistEndpoint!!,
                            )
                        }
                }
//        else if (playlistPanelRenderer.contents.firstOrNull()?.playlistPanelVideoRenderer?.navigationEndpoint?.watchPlaylistEndpoint != null) {
//
//        }
                return@runCatching NextResult(
                    title = playlistPanelRenderer.title,
                    items = playlistPanelRenderer.contents.mapNotNull(NextPage::fromPlaylistPanelContent),
                    currentIndex = playlistPanelRenderer.currentIndex,
                    lyricsEndpoint =
                        response.contents.singleColumnMusicWatchNextResultsRenderer
                            ?.tabbedRenderer
                            ?.watchNextTabbedResultsRenderer
                            ?.tabs
                            ?.getOrNull(
                                1,
                            )?.tabRenderer
                            ?.endpoint
                            ?.browseEndpoint,
                    relatedEndpoint =
                        response.contents.singleColumnMusicWatchNextResultsRenderer
                            ?.tabbedRenderer
                            ?.watchNextTabbedResultsRenderer
                            ?.tabs
                            ?.getOrNull(
                                2,
                            )?.tabRenderer
                            ?.endpoint
                            ?.browseEndpoint,
                    continuation = playlistPanelRenderer.continuations?.getContinuation(),
                    endpoint = endpoint,
                )
            } else {
                val musicPlaylistShelfContinuation = response.continuationContents?.musicPlaylistShelfContinuation!!
                return@runCatching NextResult(
                    items =
                        musicPlaylistShelfContinuation.contents.mapNotNull {
                            it.musicResponsiveListItemRenderer?.let { renderer ->
                                NextPage.fromMusicResponsiveListItemRenderer(renderer)
                            }
                        },
                    continuation =
                        musicPlaylistShelfContinuation.continuations
                            ?.firstOrNull()
                            ?.nextContinuationData
                            ?.continuation,
                    endpoint =
                        WatchEndpoint(
                            videoId = null,
                            playlistId = null,
                            playlistSetVideoId = null,
                            params = null,
                            index = null,
                            watchEndpointMusicSupportedConfigs = null,
                        ),
                )
            }
        }

    suspend fun lyrics(endpoint: BrowseEndpoint): Result<String?> =
        runCatching {
            val response = ytMusic.browse(WEB_REMIX, endpoint.browseId, endpoint.params).body<BrowseResponse>()
            response.contents
                ?.sectionListRenderer
                ?.contents
                ?.firstOrNull()
                ?.musicDescriptionShelfRenderer
                ?.description
                ?.runs
                ?.firstOrNull()
                ?.text
        }

    /**
     * Fetches official YouTube Music lyrics (Musixmatch / LyricFind) via [WEB_REMIX].
     * Note: YouTube Music's InnerTube rejects web `SAPISIDHASH` cookies on mobile `ANDROID_MUSIC`
     * with HTTP `400 INVALID_ARGUMENT`, and anonymous mobile clients receive `staticLayout: true`
     * without `cueRange`, so querying [WEB_REMIX] directly eliminates a wasted 400 round-trip per
     * track while keeping [parseAndroidMusicOfficialLyrics] available for future OAuth mobile tokens.
     */
    suspend fun officialLyrics(endpoint: BrowseEndpoint): Result<YouTubeMusicOfficialLyrics?> =
        try {
            val response = ytMusic.browse(WEB_REMIX, endpoint.browseId, endpoint.params).body<BrowseResponse>()
            val shelf =
                response.contents
                    ?.sectionListRenderer
                    ?.contents
                    ?.firstOrNull()
                    ?.musicDescriptionShelfRenderer
            val plainText =
                shelf
                    ?.description
                    ?.runs
                    ?.firstOrNull()
                    ?.text
                    ?.takeIf { it.isNotBlank() }
            val sourceMessage =
                shelf
                    ?.footer
                    ?.runs
                    ?.firstOrNull()
                    ?.text
                    ?.takeIf { it.isNotBlank() }
            Result.success(plainText?.let { YouTubeMusicOfficialLyrics.Plain(text = it, sourceMessage = sourceMessage) })
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }

    suspend fun queue(
        videoIds: List<String>? = null,
        playlistId: String? = null,
    ): Result<List<SongItem>> =
        runCatching {
            ytMusic
                .getQueue(WEB_REMIX, videoIds, playlistId)
                .body<GetQueueResponse>()
                .queueDatas
                .mapNotNull {
                    it.content.playlistPanelVideoRenderer?.let { renderer ->
                        NextPage.fromPlaylistPanelVideoRenderer(renderer)
                    }
                }
        }

    suspend fun visitorData(): String? =
        try {
            Json
                .parseToJsonElement(ytMusic.getSwJsData().bodyAsText().substring(5))
                .jsonArray[0]
                .jsonArray[2]
                .jsonArray
                .first { (it as? JsonPrimitive)?.content?.let(VISITOR_DATA_REGEX::containsMatchIn) == true }
                .jsonPrimitive.content
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }

    suspend fun accountInfo(customCookie: String? = null): Result<AccountInfo?> =
        runCatching {
            ytMusic
                .accountMenu(customCookie, WEB_REMIX)
                .apply {
                    Logger.d(TAG, this.bodyAsText())
                }.body<AccountMenuResponse>()
                .actions[0]
                .openPopupAction.popup.multiPageMenuRenderer.header
                ?.activeAccountHeaderRenderer
                ?.toAccountInfo()
        }

    suspend fun getAccountListWithPageId(customCookie: String): Result<List<AccountInfo>> =
        runCatching {
            val res =
                ytMusic
                    .getAccountSwitcherEndpoint(customCookie)
                    .bodyAsText()
                    .removePrefix(")]}'\n")
            val accountSwitcherEndpointResponse = ytMusic.normalJson.decodeFromString<AccountSwitcherEndpointResponse>(res)
            Logger.d(TAG, "Account List Response: $accountSwitcherEndpointResponse")
            accountSwitcherEndpointResponse.toListAccountInfo()
        }

    suspend fun pipeStream(
        videoId: String,
        pipedInstance: String,
    ) = runCatching {
        ytMusic.pipedStreams(videoId, pipedInstance).body<PipedResponse>()
    }

    suspend fun getLibraryPlaylists() =
        runCatching {
            ytMusic.browse(WEB_REMIX, "FEmusic_liked_playlists", setLogin = true).body<BrowseResponse>()
        }

    suspend fun getMixedForYou() =
        runCatching {
            ytMusic.browse(WEB_REMIX, "FEmusic_mixed_for_you", setLogin = true).body<BrowseResponse>()
        }

    @JvmInline
    value class SearchFilter(
        val value: String,
    ) {
        companion object {
            val FILTER_SONG: SearchFilter = SearchFilter("EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D")
            val FILTER_VIDEO: SearchFilter = SearchFilter("EgWKAQIQAWoKEAkQChAFEAMQBA%3D%3D")
            val FILTER_ALBUM: SearchFilter = SearchFilter("EgWKAQIYAWoKEAkQChAFEAMQBA%3D%3D")
            val FILTER_ARTIST: SearchFilter = SearchFilter("EgWKAQIgAWoKEAkQChAFEAMQBA%3D%3D")
            val FILTER_FEATURED_PLAYLIST: SearchFilter = SearchFilter("EgeKAQQoADgBagwQDhAKEAMQBRAJEAQ%3D")
            val FILTER_COMMUNITY_PLAYLIST: SearchFilter = SearchFilter("EgeKAQQoAEABagoQAxAEEAoQCRAF")
            val FILTER_PODCAST: SearchFilter = SearchFilter("EgWKAQJQAWoIEBAQERADEBU%3D")
        }
    }

    suspend fun getYTMusicSearchSuggestions(query: String) =
        runCatching {
            val response = ytMusic.getSearchSuggestions(WEB_REMIX, query).body<GetSearchSuggestionsResponse>()
            val sections = response.contents.orEmpty().mapNotNull { it.searchSuggestionsSectionRenderer }
            val queries = mutableListOf<String>()
            val recommendedItems = mutableListOf<com.maxrave.kotlinytmusicscraper.models.YTItem>()
            for (section in sections) {
                for (content in section.contents) {
                    content.searchSuggestionRenderer
                        ?.suggestion
                        ?.runs
                        ?.joinToString(separator = "") { it.text }
                        ?.takeIf { it.isNotEmpty() }
                        ?.let(queries::add)
                    content.musicResponsiveListItemRenderer?.let { renderer ->
                        SearchSuggestionPage.fromMusicResponsiveListItemRenderer(renderer)?.let(recommendedItems::add)
                    }
                }
            }
            SearchSuggestions(
                queries = queries,
                recommendedItems = recommendedItems,
            )
        }

    suspend fun getYouTubeCaption(
        videoId: String,
        preferLang: String,
    ): Result<Pair<Transcript, Transcript?>> =
        try {
            val ytWeb = ytMusic.player(WEB, videoId, null, null).body<YouTubeInitialPage>()
            val tracks =
                ytWeb.captions
                    ?.playerCaptionsTracklistRenderer
                    ?.captionTracks
                    .orEmpty()
                    .filter { !it.baseUrl.isNullOrBlank() }
            val baseTrack =
                tracks.firstOrNull { it.kind != "asr" }
                    ?: return Result.failure(NoSuchElementException("No human captions found for $videoId"))
            val baseUrl =
                baseTrack.baseUrl
                    ?.replace("&fmt=srv3", "")
                    ?.takeIf { it.isNotBlank() }
                    ?: return Result.failure(NoSuchElementException("No captions found for $videoId"))
            val baseCaption =
                ytMusic
                    .getYouTubeCaption(baseUrl)
                    .body<Transcript>()
                    .tryDecodeText()
            val translateCaption =
                if (preferLang.isNotBlank()) {
                    try {
                        val normalizedPrefer = preferLang.lowercase().replace('_', '-')
                        val preferBase = normalizedPrefer.substringBefore('-')
                        val baseTrackLang = baseTrack.languageCode?.lowercase()?.replace('_', '-')
                        val baseMatchesPrefer =
                            baseTrackLang != null &&
                                (baseTrackLang == normalizedPrefer || baseTrackLang.substringBefore('-') == preferBase)

                        if (baseMatchesPrefer) {
                            null
                        } else {
                            val humanMatches =
                                tracks.filter { track ->
                                    track.kind != "asr" &&
                                        track.baseUrl != baseTrack.baseUrl &&
                                        track.languageCode?.lowercase()?.replace('_', '-')?.let { code ->
                                            code == normalizedPrefer || code.substringBefore('-') == preferBase
                                        } == true
                                }
                            val preferredNative =
                                humanMatches.firstOrNull {
                                    val code = it.languageCode?.lowercase()?.replace('_', '-')
                                    code == normalizedPrefer || (preferBase == "pt" && code == "pt-br")
                                } ?: humanMatches.firstOrNull()

                            val translatedUrl =
                                preferredNative?.baseUrl?.replace("&fmt=srv3", "")?.takeIf { it.isNotBlank() }
                                    ?: "$baseUrl&tlang=$preferLang"

                            ytMusic
                                .getYouTubeCaption(translatedUrl)
                                .body<Transcript>()
                                .tryDecodeText()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e.printStackTrace()
                        null
                    }
                } else {
                    null
                }
            Result.success(baseCaption to translateCaption)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }

    suspend fun scrapeYouTube(videoId: String) =
        runCatching {
            ytMusic.scrapeYouTube(videoId).body<String>()
        }

    suspend fun removeItemYouTubePlaylist(
        playlistId: String,
        videoId: String,
        setVideoId: String,
    ) = runCatching {
        ytMusic.removeItemYouTubePlaylist(playlistId, videoId, setVideoId).status.value
    }

    suspend fun addPlaylistItem(
        playlistId: String,
        videoId: String,
    ) = runCatching {
        ytMusic.addItemYouTubePlaylist(playlistId, videoId).body<AddItemYouTubePlaylistResponse>()
    }

    /**
     * Move a playlist item before another item in a YouTube playlist.
     * @param playlistId The YouTube playlist ID
     * @param setVideoId The setVideoId of the item to move
     * @param movedSetVideoIdSuccessor The setVideoId of the item that should come AFTER the moved item.
     *        If null, the item is moved to the end of the playlist.
     * @return Result<Int> HTTP status code
     */
    suspend fun movePlaylistItem(
        playlistId: String,
        setVideoId: String,
        movedSetVideoIdSuccessor: String? = null,
    ) = runCatching {
        ytMusic.moveItemYouTubePlaylist(playlistId, setVideoId, movedSetVideoIdSuccessor).status.value
    }

    suspend fun editPlaylist(
        playlistId: String,
        title: String,
    ) = runCatching {
        ytMusic.editYouTubePlaylist(playlistId, title).status.value
    }

    /**
     * Puts a custom cover on a YouTube Music playlist.
     *
     * Three legs, because that is what the web client does: reserve a resumable upload slot, send
     * the bytes, then attach the returned blob to the playlist. The upload id comes back as a
     * response HEADER (`x-guploader-uploadid`) with an empty body, which is easy to miss.
     *
     * Returns the HTTP status of the final attach, the same way [editPlaylist] does — the response
     * body is a fresh playlist header, and nothing here needs to read it back.
     */
    suspend fun setPlaylistCustomThumbnail(
        playlistId: String,
        image: ByteArray,
    ) = runCatching {
        val uploadId =
            ytMusic
                .getPlaylistThumbnailUploadSlot(image.size)
                .headers["x-guploader-uploadid"]
                ?: throw IllegalStateException("No upload id returned for playlist thumbnail")
        // bodyAsText + manual decode, NOT body<T>(): this endpoint answers with JSON but does not
        // label it as such — the response carries an html content type — so ContentNegotiation
        // never engages and body<T>() fails with "expected ImageUploadResponse but was
        // SourceByteReadChannel" on an otherwise perfectly good 200.
        val blobId =
            Json { ignoreUnknownKeys = true }
                .decodeFromString<ImageUploadResponse>(
                    ytMusic.uploadPlaylistThumbnail(uploadId, image).bodyAsText(),
                ).encryptedBlobId
        ytMusic.setYouTubePlaylistCustomThumbnail(playlistId, blobId).status.value
    }

    suspend fun createPlaylist(
        title: String,
        listVideoId: List<String>?,
        description: String? = null,
        privacyStatus: String = CreatePlaylistBody.PrivacyStatus.PRIVATE,
    ) = runCatching {
        ytMusic.createYouTubePlaylist(title, listVideoId, description, privacyStatus).body<CreatePlaylistResponse>()
    }

    suspend fun deletePlaylist(playlistId: String) =
        runCatching {
            ytMusic.deleteYouTubePlaylist(playlistId).status.value
        }

    /**
     * Subscribes the signed-in account to a channel.
     *
     * Returns the HTTP status rather than a parsed body, the same way the like endpoints do —
     * these calls answer with an empty payload, so the status is the whole result.
     */
    suspend fun subscribeChannel(channelId: String) =
        runCatching {
            ytMusic.subscribeChannel(channelId).status.value
        }

    suspend fun unsubscribeChannel(channelId: String) =
        runCatching {
            ytMusic.unsubscribeChannel(channelId).status.value
        }

    suspend fun addToLiked(mediaId: String) =
        runCatching {
            ytMusic.addToLiked(mediaId).status.value
        }

    suspend fun addToDisliked(mediaId: String) =
        runCatching {
            ytMusic.addToDisliked(mediaId).status.value
        }

    suspend fun removeFromLiked(mediaId: String) =
        runCatching {
            ytMusic.removeFromLiked(mediaId).status.value
        }

    suspend fun getSimpMusicChart() =
        runCatching {
            ytMusic.getSimpMusicChart().body<SimpMusicChartResponse>()
        }

    /**
     * Fetch the remote app config (TIDAL credentials) from GitHub raw.
     * Returns a [Result] so callers can fall back silently when the fetch/parse fails.
     */
    suspend fun getTidalRemoteConfig(dev: Boolean = false): Result<RemoteConfig> =
        runCatching {
            ytMusic.getTidalRemoteConfig(dev)
        }

    /**
     * Search Tidal official API for metadata (bpm, key, keyScale).
     * Disabled because TIDAL public credentials are blocked (HTTP 429).
     */
    suspend fun searchTidalMetadata(
        query: String,
        durationSeconds: Int,
    ): Result<TidalMetadataResult> = Result.failure(UnsupportedOperationException("TIDAL metadata lookup disabled"))

    // Any format carrying a signatureCipher would do; medium Opus is the one YouTube returns for
    // every video, logged in or not, which is why the lookup pins that itag rather than scanning.
    /**
     * Which extractor and cipher decoder produced this video's URLs in THIS run of the app, or null
     * if it has not been extracted yet. Diagnostic only — see [com.maxrave.kotlinytmusicscraper.extractor.ExtractSource].
     */
    fun getExtractSource(videoId: String): String? = ExtractSource.of(videoId)

    private fun getNParam(listFormat: List<PlayerResponse.StreamingData.Format>): String? =
        listFormat
            .firstOrNull { it.itag == ITAG.AUDIO_OPUS_MEDIUM }
            ?.let { format ->
                val sc = format.signatureCipher ?: format.url ?: return null
                val params = parseQueryString(sc)
                val url =
                    params["url"]?.let { URLBuilder(it) }
                        ?: run {
                            Logger.e(TAG, "Could not parse cipher url")
                            return null
                        }
                url.parameters["n"]
            }

    fun download(
        track: SongItem,
        filePath: String,
        videoId: String,
        isVideo: Boolean = false,
        requestedItag: Int = ITAG.AUDIO_OPUS_MEDIUM,
    ): Flow<DownloadProgress> =
        channelFlow {
            // Video if videoId is not null
            trySend(DownloadProgress(0.01f))
            var playerResult =
                player(
                    videoId = videoId,
                    isVideo = isVideo,
                    sendPlaybackTracking = false,
                )
            if (playerResult.isFailure) {
                val failure = playerResult.exceptionOrNull()
                if (failure is CancellationException) throw failure
                if (failure is StreamResolutionException &&
                    (
                        failure.reason == StreamResolutionException.Reason.NO_NETWORK ||
                            failure.reason == StreamResolutionException.Reason.EXTRACTOR_EXHAUSTED
                    )
                ) {
                    val backoffDelaysMs = longArrayOf(1_000L, 2_000L)
                    for (delayMs in backoffDelaysMs) {
                        delay(delayMs)
                        playerResult =
                            player(
                                videoId = videoId,
                                isVideo = isVideo,
                                sendPlaybackTracking = false,
                            )
                        if (playerResult.isSuccess) break
                        val retryErr = playerResult.exceptionOrNull()
                        if (retryErr is CancellationException) throw retryErr
                        if (retryErr !is StreamResolutionException ||
                            (
                                retryErr.reason != StreamResolutionException.Reason.NO_NETWORK &&
                                    retryErr.reason != StreamResolutionException.Reason.EXTRACTOR_EXHAUSTED
                            )
                        ) {
                            break
                        }
                    }
                }
            }
            playerResult
                .onSuccess { playerResponse ->
                    // A live broadcast has no file to save: player() hands it back as an HLS
                    // playlist with every format emptied, which would otherwise surface as the
                    // misleading "Audio format url is null" below.
                    if (playerResponse.second.videoDetails?.isLive == true) {
                        trySend(DownloadProgress.failed("Live streams cannot be downloaded"))
                        return@channelFlow
                    }
                    val allAudioFormats =
                        (
                            playerResponse.second.streamingData?.formats.orEmpty() +
                                playerResponse.second.streamingData?.adaptiveFormats.orEmpty()
                        ).filter { it.isAudio && !it.url.isNullOrEmpty() }
                    val nonDrcAudio = allAudioFormats.filterNot { it.isDrcAudio }
                    val twinItag = ITAG.highQualityTwinOf(requestedItag)
                    fun List<PlayerResponse.StreamingData.Format>.pickAudio(): PlayerResponse.StreamingData.Format? =
                        firstOrNull { it.itag == requestedItag }
                            ?: twinItag?.let { twin -> firstOrNull { it.itag == twin } }
                            ?: firstOrNull { it.itag == ITAG.AUDIO_OPUS_MEDIUM }
                            ?: firstOrNull { it.itag == ITAG.AUDIO_AAC_MEDIUM }
                            ?: maxByOrNull { it.bitrate }
                    val audioFormat = nonDrcAudio.pickAudio() ?: allAudioFormats.pickAudio()
                    val videoFormat =
                        listOf(
                            playerResponse.second.streamingData
                                ?.formats
                                ?.filter { !it.isAudio && it.url != null }
                                ?.maxByOrNull { it.bitrate },
                            playerResponse.second.streamingData
                                ?.adaptiveFormats
                                ?.filter { !it.isAudio && it.url != null }
                                ?.maxByOrNull { it.bitrate },
                        ).maxByOrNull { it?.bitrate ?: 0 }
                    Logger.d(TAG, "Audio Format $audioFormat")
                    Logger.d(TAG, "Video Format $videoFormat")
                    val audioUrl =
                        audioFormat?.url ?: run {
                            trySend(DownloadProgress.failed("Audio format url is null"))
                            return@channelFlow
                        }
                    if (isVideo) {
                        runCatching {
                            val videoUrl = videoFormat?.url ?: throw Exception("Video format url is null")
                            val downloadAudioJob = ytMusic.download(audioUrl, ("$filePath.webm"))
                            val downloadVideoJob = ytMusic.download(videoUrl, ("$filePath.mp4"))
                            combine(downloadVideoJob, downloadAudioJob) { videoProgress, audioProgress ->
                                Pair(videoProgress, audioProgress)
                            }.collectLatest { (videoProgress, audioProgress) ->
                                if (videoProgress.isFailedDownload() || audioProgress.isFailedDownload()) {
                                    throw Exception("Download failed")
                                }
                                if (!videoProgress.first || !audioProgress.first) {
                                    trySend(
                                        DownloadProgress(
                                            videoDownloadProgress = videoProgress.second,
                                            audioDownloadProgress = audioProgress.second,
                                            downloadSpeed = if (videoProgress.third != 0) videoProgress.third else audioProgress.third,
                                        ),
                                    )
                                } else {
                                    trySend(DownloadProgress.MERGING)
                                    trySend(
                                        ytMusic.mergeAudioVideoDownload(
                                            filePath,
                                        ),
                                    )
                                }
                            }
                        }.onSuccess {
                            Logger.d(TAG, "Download Video Success")
                        }.onFailure {
                            if (it is CancellationException) throw it
                            it.printStackTrace()
                            trySend(DownloadProgress.failed(it.message ?: "Download failed"))
                        }
                    } else {
                        // Song if url is not null
                        runCatching {
                            ytMusic
                                .download(audioUrl, ("$filePath.webm"))
                                .collect { downloadProgress ->
                                    if (!downloadProgress.first) {
                                        trySend(DownloadProgress(audioDownloadProgress = downloadProgress.second))
                                    } else if (downloadProgress.isFailedDownload()) {
                                        throw Exception("Download failed")
                                    } else {
                                        trySend(DownloadProgress(audioDownloadProgress = 1f, isDone = true))
                                    }
                                }
                        }.onSuccess {
                            Logger.d(TAG, "Download only Audio Success")
                            // Convert to mp3
                            trySend(
                                ytMusic.saveAudioWithThumbnail(
                                    filePath,
                                    track,
                                ),
                            )
                        }.onFailure { e ->
                            if (e is CancellationException) throw e
                            e.printStackTrace()
                            trySend(DownloadProgress.failed(e.message ?: "Download failed"))
                        }
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    it.printStackTrace()
                    Logger.d(TAG, "Player Response is null")
                    trySend(DownloadProgress.failed(it.message ?: "Player response is null"))
                }
        }.flowOn(Dispatchers.IO)

    private fun Triple<Boolean, Float, Int>.isFailedDownload(): Boolean = first && second < 1f

    suspend fun is403Url(url: String) = ytMusic.is403Url(url)

    /** Warm the stream decipher pipeline and anonymous VISIONOS visitorData ahead of the first play. */
    fun warmUpDecoder() {
        ytMusic.warmUpExtractor()
        warmUpScope.launch {
            runCatching { getVisionOsVisitorData() }
        }
    }

    @OptIn(ExperimentalTime::class)
    fun onStreamRejected(videoId: String) {
        val nowMs = Clock.System.now().toEpochMilliseconds()
        directTempRejectedIds.value =
            (directTempRejectedIds.value + videoId).let { set ->
                if (set.size > 32) set.drop(set.size - 32).toSet() else set
            }
        val rejection = directAudioFastPath.recordStreamRejected(videoId, nowMs)
        if (rejection.ownedByVisionOs) {
            if (rejection.enteredCooldown) {
                invalidateVisionOsVisitorData()
                Logger.w(TAG, "VISIONOS stream rejected for $videoId (2nd distinct track); revoking trust and cooling down (backoff 3m→10m→30m)")
            } else {
                Logger.w(TAG, "VISIONOS stream rejected for $videoId; revoking trust and keeping VISIONOS available for next track")
            }
            return
        }
        val fallbackClient = directFallbackClientHealth.recordRejected(videoId, nowMs)
        if (fallbackClient != null) {
            Logger.w(TAG, "$fallbackClient direct fallback stream rejected for $videoId; skipping on retry")
            return
        }
        ytMusic.onStreamRejected(videoId)
    }

    @OptIn(ExperimentalTime::class)
    fun onStreamPlaybackConfirmed(videoId: String) {
        if (videoId.isBlank()) return
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val ownedByVisionOs = directAudioFastPath.confirmPlayback(videoId, nowMs)
        directFallbackClientHealth.confirmPlayback(videoId)
        ytMusic.onStreamPlaybackConfirmed(videoId)
        if (ownedByVisionOs) {
            StreamHealthRegistry.clearBotCheck()
            NetworkCoordinator.clearOfflineOrDnsError()
        }
    }

    fun clearExtractorTrust() {
        directTempRejectedIds.value = emptySet()
        directAudioFastPath.clear()
        directFallbackClientHealth.clear()
        StreamHealthRegistry.clearBotCheck()
        invalidateVisionOsVisitorData()
        ytMusic.clearExtractorTrust()
    }

    companion object {
        const val MAX_GET_QUEUE_SIZE = 1000

        // Visitor data is a base64 protobuf: bytes 0x0a 0x0b (field 1, length 11) then an 11-char
        // id. "Cg" is fixed; the third char encodes the top 2 bits of the id's first byte, so it is
        // "s" for a digit or "-" and "t" for a letter or "_" ("u"/"v" only for a non-ASCII byte).
        // Matching "Cgt" alone missed every id starting with a digit.
        private val VISITOR_DATA_REGEX = Regex("^Cg[stuv][A-Za-z0-9_-]{15,}")

        const val DEFAULT_VISITOR_DATA = "CgtsZG1ySnZiQWtSbyiMjuGSBg%3D%3D"

    }
}

internal fun buildDirectFallbackClients(
    altClientTried: Boolean,
    hasLoginCookie: Boolean,
    skipAnonymous: Boolean = false,
): List<Pair<YouTubeClient, Boolean>> =
    buildList {
        if (skipAnonymous) {
            if (hasLoginCookie) {
                add(TVHTML5 to true)
                add(WEB_CREATOR to true)
            }
        } else {
            add(IOS_PRODUCER to false)
            add(TVHTML5 to hasLoginCookie)
            if (hasLoginCookie) {
                add(WEB_CREATOR to true)
            }
            if (!altClientTried) add(ANDROID to false)
        }
    }

private val INNERTUBE_ERROR_STATUS_REGEX = Regex(""""status"\s*:\s*"([A-Z0-9_]+)"""")
private val HTTP_CODE_REGEX = Regex("""invalid:\s*(\d{3})\b""")

internal fun summarizeDirectFallbackError(error: Throwable): String {
    if (error is ResponseException) {
        val code = error.response.status.value
        val apiStatus = INNERTUBE_ERROR_STATUS_REGEX.find(error.message.orEmpty())?.groupValues?.get(1)
        return if (apiStatus != null) "HTTP $code $apiStatus" else "HTTP $code"
    }
    val rawMessage = error.message.orEmpty()
    val httpCode = HTTP_CODE_REGEX.find(rawMessage)?.groupValues?.get(1)
    val apiStatus = INNERTUBE_ERROR_STATUS_REGEX.find(rawMessage)?.groupValues?.get(1)
    if (httpCode != null) {
        return if (apiStatus != null) "HTTP $httpCode $apiStatus" else "HTTP $httpCode"
    }
    return rawMessage
        .lineSequence()
        .firstOrNull { it.isNotBlank() }
        ?.trim()
        ?.take(160)
        ?: error::class.simpleName.orEmpty()
}

private val TOPIC_SUFFIX_REGEX = Regex(" - Topic| - Chủ đề|")

internal fun buildSongInfoFromNext(
    videoId: String,
    ytNext: NextResponse,
    returnYouTubeDislikeResponse: ReturnYouTubeDislikeResponse?,
): SongInfo {
    val content =
        ytNext.contents.twoColumnWatchNextResults
            ?.results
            ?.results
            ?.content
    val videoSecondary =
        content?.find { it?.videoSecondaryInfoRenderer != null }?.videoSecondaryInfoRenderer
    val videoPrimary =
        content?.find { it?.videoPrimaryInfoRenderer != null }?.videoPrimaryInfoRenderer
    val owner = videoSecondary?.owner?.videoOwnerRenderer
    val fallbackViewCount =
        videoPrimary
            ?.viewCount
            ?.videoViewCountRenderer
            ?.viewCount
            ?.simpleText
            ?.filter { it.isDigit() }
            ?.toLongOrNull()
            ?.coerceAtMost(Int.MAX_VALUE.toLong())
            ?.toInt()
    return SongInfo(
        videoId = videoId,
        author =
            owner?.title?.runs?.firstOrNull()?.text?.replace(
                TOPIC_SUFFIX_REGEX,
                "",
            ),
        authorId = owner?.navigationEndpoint?.browseEndpoint?.browseId,
        authorThumbnail =
            owner
                ?.thumbnail
                ?.thumbnails
                ?.find { it.height == 48 }
                ?.url
                ?.replace("s48", "s544"),
        description = videoSecondary?.attributedDescription?.content,
        subscribers = owner?.subscriberCountText?.simpleText,
        uploadDate = videoPrimary?.dateText?.simpleText,
        viewCount = returnYouTubeDislikeResponse?.viewCount ?: fallbackViewCount,
        like = returnYouTubeDislikeResponse?.likes,
        dislike = returnYouTubeDislikeResponse?.dislikes,
    )
}

internal fun classifyNoStreamFailure(
    videoId: String,
    tempRes: PlayerResponse,
    extractorProducedStreams: Boolean = false,
    botCheckDetected: Boolean = false,
    isOnline: Boolean = NetworkCoordinator.isOnline,
    extractorContentRefusal: String? = null,
): StreamResolutionException {
    val playability = tempRes.playabilityStatus
    if (playability.status == "OK") {
        return when {
            botCheckDetected ->
                StreamResolutionException(
                    StreamResolutionException.Reason.BOT_CHECK,
                    "YouTube temporarily requested bot verification for $videoId",
                )
            extractorContentRefusal != null &&
                DirectAudioFastPathState.isExplicitPrivateOrRemovedReason(extractorContentRefusal) ->
                StreamResolutionException(
                    StreamResolutionException.Reason.REFUSED_BY_YOUTUBE,
                    "YouTube refused $videoId (UNPLAYABLE): $extractorContentRefusal",
                )
            extractorProducedStreams ->
                StreamResolutionException(
                    StreamResolutionException.Reason.UNAVAILABLE,
                    "No stream URL found for $videoId",
                )
            !isOnline ->
                StreamResolutionException(
                    StreamResolutionException.Reason.NO_NETWORK,
                    "No stream URL found for $videoId",
                )
            else ->
                StreamResolutionException(
                    StreamResolutionException.Reason.EXTRACTOR_EXHAUSTED,
                    "No stream URL found for $videoId",
                )
        }
    }
    val reasonText = playability.reason?.let { ": $it" } ?: ""
    // A premiere or scheduled live that has not started reports LIVE_STREAM_OFFLINE; that
    // is "not yet", not a refusal.
    return if (playability.status == "LIVE_STREAM_OFFLINE") {
        StreamResolutionException(
            StreamResolutionException.Reason.UNAVAILABLE,
            "The stream for $videoId has not started yet$reasonText",
        )
    } else if (botCheckDetected || DirectAudioFastPathState.isBotCheck(playability.status, playability.reason)) {
        StreamResolutionException(
            StreamResolutionException.Reason.BOT_CHECK,
            "YouTube refused $videoId (${playability.status})$reasonText",
        )
    } else {
        StreamResolutionException(
            StreamResolutionException.Reason.REFUSED_BY_YOUTUBE,
            "YouTube refused $videoId (${playability.status})$reasonText",
        )
    }
}