package com.maxrave.media3.di

import android.app.Activity
import android.content.Context
import android.content.Context.BIND_AUTO_CREATE
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.os.IBinder
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.DatabaseProvider
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.amr.AmrExtractor
import androidx.media3.extractor.flac.FlacExtractor
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.ogg.OggExtractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.ts.Ac3Extractor
import androidx.media3.extractor.ts.Ac4Extractor
import androidx.media3.extractor.ts.AdtsExtractor
import androidx.media3.extractor.wav.WavExtractor
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import com.maxrave.common.Config.CANVAS_CACHE
import com.maxrave.common.Config.DOWNLOAD_CACHE
import com.maxrave.common.Config.MAIN_PLAYER
import com.maxrave.common.Config.PLAYER_CACHE
import com.maxrave.common.Config.SERVICE_SCOPE
import com.maxrave.common.MERGING_DATA_TYPE
import com.maxrave.common.NetworkCoordinator
import com.maxrave.domain.data.player.LiveStreamRegistry
import com.maxrave.domain.extension.now
import com.maxrave.domain.extension.plusSeconds
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.handler.DownloadHandler
import com.maxrave.domain.mediaservice.handler.MediaPlayerHandler
import com.maxrave.domain.mediaservice.player.MediaPlayerInterface
import com.maxrave.domain.repository.CacheRepository
import com.maxrave.domain.repository.HomeRepository
import com.maxrave.domain.repository.LocalPlaylistRepository
import com.maxrave.domain.repository.OfflineArtworkStore
import com.maxrave.domain.repository.PlaylistRepository
import com.maxrave.domain.repository.SearchRepository
import com.maxrave.domain.repository.SongRepository
import com.maxrave.domain.repository.StreamRepository
import com.maxrave.logger.Logger
import com.maxrave.media3.cache.AndroidOfflineArtworkStore
import com.maxrave.media3.cast.CastHandoffManager
import com.maxrave.media3.waveform.WaveformReader
import com.maxrave.media3.cache.TrackCachePreloader
import com.maxrave.media3.cast.CastStreamResolver
import com.maxrave.media3.exoplayer.CrossfadeExoPlayerAdapter
import com.maxrave.media3.extension.isFullyCached
import com.maxrave.media3.repository.CacheRepositoryImpl
import com.maxrave.media3.service.SimpleMediaService
import com.maxrave.media3.service.callback.SimpleMediaSessionCallback
import com.maxrave.media3.service.download.DownloadUtils
import com.maxrave.media3.service.mediasourcefactory.LiveStreamAwareLoadErrorHandlingPolicy
import com.maxrave.media3.service.mediasourcefactory.LiveStreamDetectedException
import com.maxrave.media3.service.mediasourcefactory.MergingMediaSourceFactory
import com.maxrave.media3.service.mediasourcefactory.liveStreamDataSourceFactory
import com.maxrave.media3.utils.CoilBitmapLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import org.koin.android.ext.koin.androidApplication
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.loadKoinModules
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.simpmusic.cast.initCast
import org.simpmusic.cast.wrapWithCastPlayer
import java.net.Proxy
import kotlin.time.Duration.Companion.seconds

/**
 * Required repository first initialization
 */
@UnstableApi
private val mediaServiceModule =
    module {
        // Service
        // CoroutineScope for service
        single<CoroutineScope>(
            qualifier = named(SERVICE_SCOPE),
        ) {
            CoroutineScope(Dispatchers.Main + SupervisorJob())
        }
        // Cache
        single<DatabaseProvider> {
            provideDatabaseProvider(androidContext())
        }
        // Player Cache
        single<SimpleCache>(qualifier = named(PLAYER_CACHE)) {
            provideSimpleCache(
                context = androidContext(),
                cacheName = "exoplayer",
                cacheSize = runBlocking { get<DataStoreManager>().maxSongCacheSize.first() },
                databaseProvider = get<DatabaseProvider>(),
            )
        }
        // Download Cache
        single<SimpleCache>(qualifier = named(DOWNLOAD_CACHE)) {
            provideSimpleCache(
                context = androidContext(),
                cacheName = "download",
                cacheSize = -1,
                databaseProvider = get<DatabaseProvider>(),
            )
        }
        // Animated Artwork / Spotify Canvas Cache (bounded 64 MB LRU; opened off Main Thread via preloader)
        single<SimpleCache>(qualifier = named(CANVAS_CACHE)) {
            provideSimpleCache(
                context = androidContext(),
                cacheName = "spotifyCanvas",
                cacheSize = com.maxrave.domain.data.player.AnimatedArtworkPreloaderPolicy.CANVAS_CACHE_MAX_MB,
                databaseProvider = get<DatabaseProvider>(),
            )
        }
        single<OkHttpClient>(qualifier = named(com.maxrave.common.Config.MEDIA_OKHTTP_CLIENT)) {
            sharedMediaOkHttpClient
        }
        single<com.maxrave.domain.repository.AnimatedArtworkPreloader> {
            com.maxrave.media3.cache.AnimatedArtworkPreloaderImpl(
                context = androidContext(),
                canvasCacheProvider = { get(named(CANVAS_CACHE)) },
                httpClient = sharedMediaOkHttpClient,
            ).also { it.warmCacheAsync() }
        }
        // Persistent artwork store for downloaded and cached tracks (lazy, outside DatabaseModule).
        single<OfflineArtworkStore> {
            AndroidOfflineArtworkStore(
                directory = java.io.File(androidContext().filesDir, "offline_artwork"),
                httpClient = sharedMediaOkHttpClient,
            )
        }
        // DownloadUtils
        single<DownloadHandler> {
            DownloadUtils(
                context = androidContext(),
                playerCache = get(named(PLAYER_CACHE)),
                downloadCache = get(named(DOWNLOAD_CACHE)),
                dataStoreManager = get(),
                databaseProvider = get(),
                streamRepository = get(),
                songRepository = get(),
                proxy = provideProxy(get()),
                offlineArtworkStore = get(),
            )
        }

        // AudioAttributes
        single<AudioAttributes> {
            provideAudioAttributes()
        }

        single { StreamResolveCoordinator() }
        single<MergingMediaSourceFactory> {
            provideMergingMediaSource(
                androidContext(),
                get(named(DOWNLOAD_CACHE)),
                get(named(PLAYER_CACHE)),
                get(),
                get(named(SERVICE_SCOPE)),
                get(),
                get(),
            )
        }

        single<DefaultRenderersFactory> {
            provideRendererFactory(androidContext())
        }

        // Player exposed for MediaSession + UI (video rendering via PlayerView/PlayerSurface).
        // The adapter's ForwardingPlayer (delegating to the active ExoPlayer) is wrapped with
        // Cast support in the full build; org.simpmusic.cast no-ops back to the same instance
        // in the FOSS build, so this stays the stable session-level player either way.
        single<Player>(qualifier = named(MAIN_PLAYER)) {
            val adapter = get<MediaPlayerInterface>() as CrossfadeExoPlayerAdapter
            initCast(androidContext())
            wrapWithCastPlayer(androidContext(), adapter.forwardingPlayer)
        }

        // CoilBitmapLoader
        single<CoilBitmapLoader> {
            provideCoilBitmapLoader(androidContext(), get(named(SERVICE_SCOPE)))
        }

        // Reads a track's audio through the player's own resolving, cache-backed chain, so the
        // waveform costs no second download of what the player streams anyway.
        single<WaveformReader> {
            WaveformReader(
                context = androidContext(),
                dataSourceFactory =
                    provideResolvingDataSourceFactory(
                        androidContext(),
                        provideCacheDataSource(get(named(DOWNLOAD_CACHE)), get(named(PLAYER_CACHE)), androidContext(), provideProxy(get())),
                        get(named(DOWNLOAD_CACHE)),
                        get(named(PLAYER_CACHE)),
                        get(),
                        get(),
                        get(named(SERVICE_SCOPE)),
                        get(),
                    ),
                streamRepository = get(),
                isFullyCached = { id ->
                    get<SimpleCache>(named(DOWNLOAD_CACHE)).isFullyCached(id, 0L) ||
                        get<SimpleCache>(named(PLAYER_CACHE)).isFullyCached(id, 0L)
                },
            )
        }

        // Prevention for mid-song stalls: pulls the whole track into the player cache through the
        // same resolving chain the player streams through, with a watchdog that keeps retrying
        // until the track is fully local.
        single<TrackCachePreloader> {
            TrackCachePreloader(
                context = androidContext(),
                dataSourceFactory =
                    provideResolvingDataSourceFactory(
                        androidContext(),
                        provideCacheDataSource(get(named(DOWNLOAD_CACHE)), get(named(PLAYER_CACHE)), androidContext(), provideProxy(get())),
                        get(named(DOWNLOAD_CACHE)),
                        get(named(PLAYER_CACHE)),
                        get(),
                        get(),
                        get(named(SERVICE_SCOPE)),
                        get(),
                    ),
                downloadCache = get(named(DOWNLOAD_CACHE)),
                playerCache = get(named(PLAYER_CACHE)),
                streamRepository = get(),
                dataStoreManager = get(),
                coroutineScope = get(named(SERVICE_SCOPE)),
                songRepository = get(),
                offlineArtworkStore = get(),
            )
        }

        single<MediaPlayerInterface> {
            CrossfadeExoPlayerAdapter(
                context = androidContext(),
                coroutineScope = get(named(SERVICE_SCOPE)),
                dataStoreManager = get(),
                mediaSourceFactory = get(),
                audioAttributes = get(),
                streamRepository = get(),
                waveformReader = get(),
                trackCachePreloader = get(),
                streamResolveCoordinator = get(),
                onCorruptDownloadPurged = { videoId ->
                    runCatching { getOrNull<DownloadHandler>()?.removeDownload(videoId) }
                },
            )
        }

        // Local ↔ Cast receiver handoff. No-op when wrapWithCastPlayer returned the plain
        // ForwardingPlayer (FOSS build or no GMS on the device).
        single<CastHandoffManager> {
            CastHandoffManager(
                adapter = get<MediaPlayerInterface>() as CrossfadeExoPlayerAdapter,
                sessionPlayer = get(qualifier = named(MAIN_PLAYER)),
                resolver = CastStreamResolver(get(), get()),
                coroutineScope = get(qualifier = named(SERVICE_SCOPE)),
            ).also { it.start() }
        }

        // MediaSession Callback for main player
        single<MediaLibrarySession.Callback> {
            SimpleMediaSessionCallback(
                androidApplication(),
                get<CoroutineScope>(named(SERVICE_SCOPE)),
                get<MediaPlayerHandler>(),
                get<SearchRepository>(),
                get<SongRepository>(),
                get<LocalPlaylistRepository>(),
                get<PlaylistRepository>(),
                get<HomeRepository>(),
                get<StreamRepository>(),
            )
        }

        single<CacheRepository> {
            CacheRepositoryImpl(
                playerCache = get(named(PLAYER_CACHE)),
                downloadCache = get(named(DOWNLOAD_CACHE)),
                canvasCache = get(named(CANVAS_CACHE)),
            )
        }
    }

/**
 * How long before its stored expiry a stream URL stops being trusted. googlevideo URLs
 * live ~6h; the margin keeps playback from betting on one in its last minutes.
 */
private const val STORED_URL_EXPIRY_MARGIN_SECONDS = 600L

/** Longest a single stream resolution may take before the load fails into the retry path. */
private const val STREAM_RESOLVE_TIMEOUT_MS = 15_000L
private const val PRIMARY_RESOLVE_ATTEMPT_TIMEOUT_MS = 10_000L
private const val SECONDARY_RESOLVE_ATTEMPT_TIMEOUT_MS = 4_500L

private val transportRecoveryMutex = Mutex()

@UnstableApi
private fun provideResolvingDataSourceFactory(
    context: Context,
    cacheDataSourceFactory: DataSource.Factory,
    downloadCache: SimpleCache,
    playerCache: SimpleCache,
    dataStoreManager: DataStoreManager,
    streamRepository: StreamRepository,
    coroutineScope: CoroutineScope,
    streamResolveCoordinator: StreamResolveCoordinator,
): DataSource.Factory {
    val chunkLength = 10 * 512 * 1024L
    return ResolvingDataSource.Factory(cacheDataSourceFactory) { dataSpec ->
        val mediaId = dataSpec.key ?: error("No media id")
        val videoId = mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO)
        // A live broadcast reached a progressive source that was built before it was known to be
        // live; failing it is what gets the track rebuilt as HLS — see LiveStreamDetectedException.
        if (LiveStreamRegistry.isLive(videoId)) throw LiveStreamDetectedException(videoId)
        Logger.d("Stream", mediaId)
        Logger.d("Stream", mediaId.startsWith(MERGING_DATA_TYPE.VIDEO).toString())
        if (dataSpec.position == 0L && !mediaId.startsWith(MERGING_DATA_TYPE.VIDEO)) {
            runBlocking(Dispatchers.IO) {
                streamRepository.prepareAudioStreamForTrack(mediaId)
            }
        }
        if (!com.maxrave.media3.service.mediasourcefactory.CorruptDownloadCacheBypass.isBypassed(mediaId) &&
            downloadCache.isFullyCached(mediaId, dataSpec.position)
        ) {
            Logger.d("Stream", "Downloaded $mediaId")
            return@Factory dataSpec.subrange(dataSpec.uriPositionOffset, chunkLength)
        }
        if (playerCache.isFullyCached(mediaId, dataSpec.position)) {
            // Once per track, not once per chunk, and never while offline or immediately after a transport failure.
            if (dataSpec.position == 0L &&
                NetworkCoordinator.isOnline &&
                !NetworkCoordinator.isRecentTransportFailure(System.currentTimeMillis())
            ) {
                coroutineScope.launch(Dispatchers.IO) {
                    streamRepository.updateFormat(
                        if (mediaId.contains(MERGING_DATA_TYPE.VIDEO)) {
                            mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO)
                        } else {
                            mediaId
                        },
                    )
                }
            }
            Logger.d("Stream", "Cached $mediaId")
            // Every byte is on disk right now, so CacheDataSource can serve this chunk
            // without ever reaching upstream, and the bare media id is safe as the URI.
            //
            // It is only safe for ONE chunk though. A bare id has no scheme, so
            // DefaultDataSource routes it to FileDataSource, not to OkHttp — the failure
            // is FileNotFoundException (ERROR_CODE_IO_FILE_NOT_FOUND), which Media3 lists
            // as non-retriable and which CrossfadeExoPlayerAdapter does not recover from
            // either. Meanwhile CacheDataSource.read() walks span to span inside a single
            // open() without consulting this resolver again, so an unbounded DataSpec
            // would stake the whole remaining track on a snapshot taken here: one LRU
            // eviction (precache and downloads write to playerCache concurrently) or one
            // "clear cache" tap mid-song and playback dies with no way back.
            // Capping to chunkLength forces a re-check at every chunk boundary, so a
            // cache that shrinks under us falls back to resolving a real URL.
            return@Factory dataSpec.subrange(dataSpec.uriPositionOffset, chunkLength)
        }
        var dataSpecReturn: DataSpec = dataSpec
        var resolved = false
        var unrecoverableRefusal: String? = null
        var offlineDetected = false
        val resolveStartedAtNs = System.nanoTime()
        runCancellableStreamResolve(streamResolveCoordinator, videoId, mediaId) {
            withTimeoutOrNull(STREAM_RESOLVE_TIMEOUT_MS) {
                val isVideoTrack = mediaId.contains(MERGING_DATA_TYPE.VIDEO)
                val targetId = if (isVideoTrack) videoId else mediaId
                if (isVideoTrack) {
                    val storedVideoFormat =
                        streamRepository.getNewFormat(mediaId).lastOrNull()
                            ?: streamRepository.getNewFormat(targetId).lastOrNull()
                    var videoResolveReason = "missing_format"
                    storedVideoFormat?.let {
                        val videoUrl = it.videoUrl
                        if (videoUrl != null && it.expiredTime > now().plusSeconds(STORED_URL_EXPIRY_MARGIN_SECONDS)) {
                            Logger.d("Stream", videoUrl)
                            Logger.d("Stream", "Video from format")
                            dataSpecReturn = dataSpec.withUri(videoUrl.toUri()).subrange(dataSpec.uriPositionOffset, chunkLength)
                            resolved = true
                            return@withTimeoutOrNull
                        }
                        videoResolveReason = if (videoUrl == null) "null_video_url" else "expired_or_invalidated"
                    }
                    Logger.i("Stream", "Resolving video stream for $targetId (reason=$videoResolveReason, pos=${dataSpec.position})")
                } else {
                    val storedAudioFormat = streamRepository.getNewFormat(mediaId).lastOrNull()
                    var audioResolveReason = "missing_format"
                    storedAudioFormat?.let {
                        val audioUrl = it.audioUrl
                        if (audioUrl != null && it.expiredTime > now().plusSeconds(STORED_URL_EXPIRY_MARGIN_SECONDS)) {
                            Logger.d("Stream", audioUrl)
                            Logger.d("Stream", "Audio from format")
                            dataSpecReturn = dataSpec.withUri(audioUrl.toUri()).subrange(dataSpec.uriPositionOffset, chunkLength)
                            resolved = true
                            return@withTimeoutOrNull
                        }
                        audioResolveReason = if (audioUrl == null) "null_audio_url" else "expired_or_invalidated"
                    }
                    Logger.i("Stream", "Resolving audio stream for $mediaId (reason=$audioResolveReason, pos=${dataSpec.position})")
                }

                if (!NetworkCoordinator.isOnline) {
                    offlineDetected = true
                    Logger.w("Stream", "Offline while resolving $mediaId; skipping network resolve")
                    return@withTimeoutOrNull
                }

                suspend fun attemptStreamResolve(attemptTimeoutMs: Long): String? =
                    withTimeoutOrNull(attemptTimeoutMs) {
                        streamRepository
                            .getStream(
                                dataStoreManager,
                                targetId,
                                isDownloading = false,
                                isVideo = isVideoTrack,
                            ).lastOrNull()
                    }

                streamRepository.consumeLastOfflineError(videoId)
                val isBackgroundPreResolve =
                    NetworkCoordinator.activeMediaId != null &&
                        videoId != NetworkCoordinator.activeMediaId &&
                        NetworkCoordinator.isRecentTransportFailure(System.currentTimeMillis())

                val resolvedUrl =
                    if (isBackgroundPreResolve) {
                        transportRecoveryMutex.withLock {
                            val bgStartMs = System.currentTimeMillis()
                            if (!NetworkCoordinator.isOnline || NetworkCoordinator.isRecentOfflineOrDnsError(bgStartMs)) {
                                offlineDetected = true
                                null
                            } else {
                                attemptStreamResolve(PRIMARY_RESOLVE_ATTEMPT_TIMEOUT_MS).also { url ->
                                    if (url == null) {
                                        val nowAfterBgMs = System.currentTimeMillis()
                                        if (streamRepository.consumeLastOfflineError(videoId) ||
                                            !NetworkCoordinator.isOnline ||
                                            NetworkCoordinator.isRecentOfflineOrDnsError(nowAfterBgMs) ||
                                            (
                                                nowAfterBgMs - bgStartMs >= PRIMARY_RESOLVE_ATTEMPT_TIMEOUT_MS - 250L &&
                                                    NetworkCoordinator.isRecentTransportFailure(nowAfterBgMs)
                                            )
                                        ) {
                                            NetworkCoordinator.evictAllPools()
                                            offlineDetected = true
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        val firstStartedAtMs = System.currentTimeMillis()
                        val firstUrl = attemptStreamResolve(PRIMARY_RESOLVE_ATTEMPT_TIMEOUT_MS)
                        if (firstUrl != null || LiveStreamRegistry.isLive(videoId)) {
                            firstUrl
                        } else {
                            val nowAfterFirstMs = System.currentTimeMillis()
                            val refusal = streamRepository.consumeLastUnrecoverableError(videoId)
                            if (refusal != null) {
                                unrecoverableRefusal = refusal
                                null
                            } else if (streamRepository.consumeLastOfflineError(videoId) ||
                                !NetworkCoordinator.isOnline ||
                                NetworkCoordinator.isRecentOfflineOrDnsError(nowAfterFirstMs) ||
                                (
                                    nowAfterFirstMs - firstStartedAtMs >= PRIMARY_RESOLVE_ATTEMPT_TIMEOUT_MS - 250L &&
                                        NetworkCoordinator.isRecentTransportFailure(nowAfterFirstMs)
                                )
                            ) {
                                NetworkCoordinator.evictAllPools()
                                offlineDetected = true
                                null
                            } else {
                                Logger.w("Stream", "Primary stream resolve failed for $mediaId; evicting pools for second chance")
                                NetworkCoordinator.evictAllPools()
                                delay(350L)
                                if (NetworkCoordinator.isOnline && !NetworkCoordinator.isRecentOfflineOrDnsError(System.currentTimeMillis())) {
                                    attemptStreamResolve(SECONDARY_RESOLVE_ATTEMPT_TIMEOUT_MS).also { url ->
                                        if (url == null && (streamRepository.consumeLastOfflineError(videoId) || !NetworkCoordinator.isOnline)) {
                                            offlineDetected = true
                                        }
                                    }
                                } else {
                                    offlineDetected = true
                                    null
                                }
                            }
                        }
                    }

                resolvedUrl?.let {
                    Logger.d("Stream", it)
                    Logger.d("Stream", if (isVideoTrack) "Video" else "Audio")
                    dataSpecReturn = dataSpec.withUri(it.toUri()).subrange(dataSpec.uriPositionOffset, chunkLength)
                    resolved = true
                }
            }
        }
        // getStream above is where a live broadcast is first recognised. Its HLS playlist URL must
        // not be read as a file, so this source fails and the track is rebuilt as HLS.
        if (LiveStreamRegistry.isLive(videoId)) throw LiveStreamDetectedException(videoId)
        if (!resolved) {
            val refusal = unrecoverableRefusal ?: streamRepository.consumeLastUnrecoverableError(videoId)
            if (refusal != null) {
                Logger.w("Stream", "Unrecoverable stream failure for $mediaId: $refusal")
                throw com.maxrave.media3.service.mediasourcefactory.UnrecoverableStreamException(refusal)
            }
            val elapsedMs = (System.nanoTime() - resolveStartedAtNs) / 1_000_000
            val offline = offlineDetected || !NetworkCoordinator.isOnline
            val reason =
                when {
                    offline -> "offline"
                    elapsedMs >= STREAM_RESOLVE_TIMEOUT_MS -> "timeout"
                    else -> "no URL returned"
                }
            if (offline) {
                Logger.w("Stream", "Deferred stream URL resolve for $mediaId ($reason after ${elapsedMs}ms)")
                throw com.maxrave.media3.service.mediasourcefactory.OfflineStreamException(
                    "Offline while resolving stream URL for $mediaId",
                )
            } else {
                Logger.e("Stream", "Failed to resolve stream URL for $mediaId ($reason after ${elapsedMs}ms)")
            }
            throw java.io.IOException("Failed to resolve stream URL for $mediaId")
        }
        return@Factory dataSpecReturn
    }
}

@UnstableApi
private fun provideExtractorFactory(): ExtractorsFactory =
    ExtractorsFactory {
        arrayOf(
            FlacExtractor(
                FlacExtractor.FLAG_DISABLE_ID3_METADATA,
            ),
            MatroskaExtractor(
                DefaultSubtitleParserFactory(),
            ),
            FragmentedMp4Extractor(
                DefaultSubtitleParserFactory(),
            ),
            Mp4Extractor(
                DefaultSubtitleParserFactory(),
            ),
        )
    }

/**
 * Full-format extractors for local device audio (`MP3`, `FLAC`, `WAV`, `M4A`, `AAC`, `OGG`,
 * `Opus`, `WebM`, `AMR`, etc.). Kept separate from [provideExtractorFactory] so online YouTube
 * streams keep their minimal extractor set while offline device files never hit
 * `ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED` (3003).
 */
@UnstableApi
internal fun provideLocalDeviceExtractorFactory(): ExtractorsFactory =
    ExtractorsFactory {
        val subtitleParserFactory = DefaultSubtitleParserFactory()
        arrayOf(
            Mp3Extractor(
                Mp3Extractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING or
                    Mp3Extractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING_ALWAYS,
            ),
            Mp4Extractor(subtitleParserFactory),
            FragmentedMp4Extractor(subtitleParserFactory),
            FlacExtractor(),
            OggExtractor(),
            WavExtractor(),
            MatroskaExtractor(subtitleParserFactory),
            AdtsExtractor(
                AdtsExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING or
                    AdtsExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING_ALWAYS,
            ),
            AmrExtractor(
                AmrExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING or
                    AmrExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING_ALWAYS,
            ),
            Ac3Extractor(),
            Ac4Extractor(),
        )
    }

private inline fun <T> runCancellableStreamResolve(
    coordinator: StreamResolveCoordinator,
    key: String,
    label: String,
    crossinline block: suspend CoroutineScope.() -> T,
): T =
    try {
        runBlocking(Dispatchers.IO) {
            val resolveJob = coroutineContext[Job]
            val unregister =
                if (resolveJob != null) {
                    coordinator.register(key, resolveJob)
                } else {
                    {}
                }
            try {
                block()
            } finally {
                unregister()
            }
        }
    } catch (e: CancellationException) {
        Logger.d("Stream", "Cancelled stream resolve for $label")
        throw com.maxrave.media3.service.mediasourcefactory.StreamResolveCancelledException(label, e)
    }

@UnstableApi
private fun provideMediaSourceFactory(
    context: Context,
    downloadCache: SimpleCache,
    playerCache: SimpleCache,
    streamRepository: StreamRepository,
    dataStoreManager: DataStoreManager,
    coroutineScope: CoroutineScope,
    streamResolveCoordinator: StreamResolveCoordinator,
): DefaultMediaSourceFactory =
    DefaultMediaSourceFactory(
        provideResolvingDataSourceFactory(
            context,
            provideCacheDataSource(
                downloadCache,
                playerCache,
                context,
                provideProxy(dataStoreManager),
            ),
            downloadCache,
            playerCache,
            dataStoreManager,
            streamRepository,
            coroutineScope,
            streamResolveCoordinator,
        ),
        provideExtractorFactory(),
    ).setLoadErrorHandlingPolicy(LiveStreamAwareLoadErrorHandlingPolicy())

/** The proxy the user configured, for every HTTP source the player opens. */
private fun provideProxy(dataStoreManager: DataStoreManager): Proxy? =
    dataStoreManager.getJVMProxy()?.let {
        Proxy(
            when (it.type) {
                DataStoreManager.ProxyType.PROXY_TYPE_HTTP -> Proxy.Type.HTTP
                DataStoreManager.ProxyType.PROXY_TYPE_SOCKS -> Proxy.Type.SOCKS
            },
            java.net.InetSocketAddress(it.host, it.port),
        )
    }

/**
 * HLS for live broadcasts. The playlist placeholder is resolved through the same getStream every
 * other track uses, which answers with the broadcast's HLS playlist once it knows the video is live.
 */
@UnstableApi
private fun provideLiveStreamMediaSourceFactory(
    context: Context,
    streamRepository: StreamRepository,
    dataStoreManager: DataStoreManager,
    streamResolveCoordinator: StreamResolveCoordinator,
): HlsMediaSource.Factory =
    HlsMediaSource.Factory(
        liveStreamDataSourceFactory(provideHttpDataSourceFactory(context, provideProxy(dataStoreManager))) { videoId ->
            val url =
                runCancellableStreamResolve(streamResolveCoordinator, videoId, videoId) {
                    withTimeoutOrNull(STREAM_RESOLVE_TIMEOUT_MS) {
                        streamRepository
                            .getStream(
                                dataStoreManager,
                                videoId,
                                isDownloading = false,
                                isVideo = false,
                            ).lastOrNull()
                    }
                }
            if (url != null && !LiveStreamRegistry.isLive(videoId)) {
                throw com.maxrave.media3.service.mediasourcefactory.LiveStreamEndedException(videoId)
            }
            if (url == null) {
                streamRepository.consumeLastUnrecoverableError(videoId)?.let { refusal ->
                    throw com.maxrave.media3.service.mediasourcefactory.UnrecoverableStreamException(refusal)
                }
                if (streamRepository.consumeLastOfflineError(videoId) || !NetworkCoordinator.isOnline) {
                    throw com.maxrave.media3.service.mediasourcefactory.OfflineStreamException(
                        "Offline while resolving live stream URL for $videoId",
                    )
                }
            }
            url
        },
    ).setLoadErrorHandlingPolicy(LiveStreamAwareLoadErrorHandlingPolicy())

@OptIn(UnstableApi::class)
private fun provideMergingMediaSource(
    context: Context,
    downloadCache: SimpleCache,
    playerCache: SimpleCache,
    streamRepository: StreamRepository,
    coroutineScope: CoroutineScope,
    dataStoreManager: DataStoreManager,
    streamResolveCoordinator: StreamResolveCoordinator,
): MergingMediaSourceFactory =
    MergingMediaSourceFactory(
        provideMediaSourceFactory(
            context,
            downloadCache,
            playerCache,
            streamRepository,
            dataStoreManager,
            coroutineScope,
            streamResolveCoordinator,
        ),
        provideLiveStreamMediaSourceFactory(
            context,
            streamRepository,
            dataStoreManager,
            streamResolveCoordinator,
        ),
        ProgressiveMediaSource.Factory(
            DefaultDataSource.Factory(context),
            provideLocalDeviceExtractorFactory(),
        ),
        dataStoreManager,
        context,
        downloadCache,
        playerCache,
        coroutineScope,
    )

@UnstableApi
private fun provideRendererFactory(context: Context): DefaultRenderersFactory =
    object : DefaultRenderersFactory(context) {
        init {
            // A platform decoder that fails to init or decode gets a second chance on
            // another decoder instead of failing the track outright.
            setEnableDecoderFallback(true)
        }

        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean,
        ): AudioSink =
            DefaultAudioSink
                .Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessorChain(
                    DefaultAudioSink.DefaultAudioProcessorChain(
                        emptyArray(),
                        SilenceSkippingAudioProcessor(
                            2_000_000,
                            20_000f / 2_000_000f,
                            2_000_000,
                            0,
                            256,
                        ),
                        SonicAudioProcessor(),
                    ),
                ).build()
    }

@UnstableApi
private fun provideCacheDataSource(
    downloadCache: SimpleCache,
    playerCache: SimpleCache,
    context: Context,
    proxy: Proxy? = null,
): DataSource.Factory {
    val playerCacheFactory =
        CacheDataSource
            .Factory()
            .setCache(playerCache)
            .setUpstreamDataSourceFactory(provideHttpDataSourceFactory(context, proxy))
    val downloadAndPlayerFactory =
        CacheDataSource
            .Factory()
            .setCache(downloadCache)
            .setUpstreamDataSourceFactory(playerCacheFactory)
            .setCacheWriteDataSinkFactory(null)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    return DataSource.Factory {
        val downloadSource = downloadAndPlayerFactory.createDataSource()
        val playerOnlySource = playerCacheFactory.createDataSource()
        object : DataSource {
            private var activeSource: DataSource? = null

            override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
                downloadSource.addTransferListener(transferListener)
                playerOnlySource.addTransferListener(transferListener)
            }

            override fun open(dataSpec: androidx.media3.datasource.DataSpec): Long {
                val target =
                    if (com.maxrave.media3.service.mediasourcefactory.CorruptDownloadCacheBypass.isBypassed(dataSpec.key)) {
                        playerOnlySource
                    } else {
                        downloadSource
                    }
                activeSource = target
                return target.open(dataSpec)
            }

            override fun read(
                buffer: ByteArray,
                offset: Int,
                length: Int,
            ): Int = activeSource?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

            override fun getUri(): android.net.Uri? = activeSource?.uri

            override fun getResponseHeaders(): Map<String, List<String>> =
                activeSource?.responseHeaders ?: emptyMap()

            override fun close() {
                activeSource?.close()
                activeSource = null
            }
        }
    }
}

@Volatile
private var sharedMediaOkHttpInitialized = false

internal val sharedMediaOkHttpClient: OkHttpClient by lazy {
    sharedMediaOkHttpInitialized = true
    NetworkCoordinator.registerEvictHandler {
        if (sharedMediaOkHttpInitialized) {
            sharedMediaOkHttpClient.connectionPool.evictAll()
        }
    }
    OkHttpClient
        .Builder()
        .connectionPool(okhttp3.ConnectionPool(8, 60, java.util.concurrent.TimeUnit.SECONDS))
        .retryOnConnectionFailure(true)
        .connectTimeout(8.seconds)
        .readTimeout(15.seconds)
        .build()
}

/** The network underneath every player source: shared OkHttp pool behind the user's proxy, with header logging in debug builds. */
@UnstableApi
private fun provideHttpDataSourceFactory(
    context: Context,
    proxy: Proxy?,
): DataSource.Factory {
    val isDebuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    val client =
        sharedMediaOkHttpClient
            .newBuilder()
            .proxy(proxy)
            .apply {
                if (isDebuggable) {
                    addInterceptor(
                        HttpLoggingInterceptor().apply {
                            level = HttpLoggingInterceptor.Level.HEADERS
                        },
                    )
                }
            }.build()
    return DefaultDataSource.Factory(
        context,
        OkHttpDataSource.Factory(client)
            // Keep in sync with YouTubeClient.USER_AGENT_WEB (:media3 does not depend on :kotlinYtmusicScraper)
            .setUserAgent(
                "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36",
            ),
    )
}

@UnstableApi
private fun provideAudioAttributes(): AudioAttributes =
    AudioAttributes
        .Builder()
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .setUsage(C.USAGE_MEDIA)
        .build()

@UnstableApi
private fun provideDatabaseProvider(context: Context) = StandaloneDatabaseProvider(context)

@UnstableApi
private fun provideSimpleCache(
    context: Context,
    cacheName: String,
    cacheSize: Int = -1,
    databaseProvider: DatabaseProvider,
) = SimpleCache(
    context.filesDir.resolve(cacheName),
    when (cacheSize) {
        -1 -> NoOpCacheEvictor()
        else -> LeastRecentlyUsedCacheEvictor(cacheSize * 1024 * 1024L)
    },
    databaseProvider,
)

@UnstableApi
private fun provideCoilBitmapLoader(
    context: Context,
    coroutineScope: CoroutineScope,
): CoilBitmapLoader = CoilBitmapLoader(context, coroutineScope)

@OptIn(UnstableApi::class)
fun loadMediaService() {
    loadKoinModules(mediaServiceModule)
}

@OptIn(UnstableApi::class)
fun startService(
    context: Context,
    serviceConnection: ServiceConnection,
) {
    val intent = Intent(context, SimpleMediaService::class.java)
    context.bindService(intent, serviceConnection, BIND_AUTO_CREATE)
    Logger.d("Service", "Service bound")
}

@OptIn(UnstableApi::class)
fun stopService(context: Context) {
    context.stopService(Intent(context, SimpleMediaService::class.java))
}

@OptIn(UnstableApi::class)
fun setServiceActivitySession(
    context: Context,
    cls: Class<out Activity>,
    musicService: IBinder?,
) {
    (musicService as? SimpleMediaService.MusicBinder)?.setActivitySession(context, cls)
}