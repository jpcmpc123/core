package com.maxrave.media3.ui

import android.app.PictureInPictureParams
import android.content.Context
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.compose.PlayerSurface
import androidx.media3.ui.compose.SURFACE_TYPE_SURFACE_VIEW
import androidx.media3.ui.compose.SURFACE_TYPE_TEXTURE_VIEW
import androidx.media3.ui.compose.modifiers.resizeWithContentScale
import androidx.media3.ui.compose.state.rememberPresentationState
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.maxrave.common.Config
import com.maxrave.domain.data.model.metadata.Lyrics
import com.maxrave.domain.data.model.streams.TimeLine
import com.maxrave.domain.data.model.ui.ScreenSizeInfo
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.logger.Logger
import com.maxrave.media3.ui.extension.KeepScreenOn
import org.koin.compose.koinInject
import org.koin.core.qualifier.named
import kotlin.math.roundToInt

private val RICH_SYNC_TIMESTAMP_REGEX = Regex("""<\d{2}:\d{2}\.\d{2,3}>\s*""")

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun MediaPlayerView(
    modifier: Modifier = Modifier,
    context: Context,
    density: Density,
    url: String,
    screenSize: ScreenSizeInfo,
    cropToBounds: Boolean = false,
    onFirstFrame: () -> Unit = {},
    useSharedHost: Boolean = false,
    showBlackShutter: Boolean = true,
    onDefinitiveUrlFailure: (String) -> Unit = {},
    onSurfaceReset: () -> Unit = {},
) {
    val canvasCache: SimpleCache = koinInject<SimpleCache>(named(Config.CANVAS_CACHE))
    val preloader: com.maxrave.domain.repository.AnimatedArtworkPreloader? =
        remember {
            org.koin.mp.KoinPlatform
                .getKoin()
                .getOrNull<com.maxrave.domain.repository.AnimatedArtworkPreloader>()
        }

    var widthPx by rememberSaveable {
        mutableIntStateOf(screenSize.wPX)
    }

    var keepScreenOn by remember {
        mutableStateOf(false)
    }

    val currentOnDefinitiveFailure by rememberUpdatedState(onDefinitiveUrlFailure)
    val currentOnFirstFrame by rememberUpdatedState(onFirstFrame)
    val currentOnSurfaceReset by rememberUpdatedState(onSurfaceReset)
    val currentUrl by rememberUpdatedState(url)

    val resolvedUrl = remember(url, preloader) { preloader?.resolvePlaybackUrl(url) ?: url }
    val currentResolvedUrl by rememberUpdatedState(resolvedUrl)

    val hostPlayerGeneration = if (useSharedHost) AnimatedArtworkPlayerHost.playerGeneration else 0
    val exoPlayer =
        if (useSharedHost) {
            remember(context, canvasCache, hostPlayerGeneration) {
                AnimatedArtworkPlayerHost.getOrCreatePlayer(context, canvasCache)
            }
        } else {
            remember(context, canvasCache) {
                val cacheSink =
                    CacheDataSink
                        .Factory()
                        .setCache(canvasCache)
                val upstreamFactory = DefaultDataSource.Factory(context, DefaultHttpDataSource.Factory())
                val downStreamFactory = FileDataSource.Factory()
                val cacheDataSourceFactory =
                    CacheDataSource
                        .Factory()
                        .setCache(canvasCache)
                        .setCacheWriteDataSinkFactory(cacheSink)
                        .setCacheReadDataSourceFactory(downStreamFactory)
                        .setUpstreamDataSourceFactory(upstreamFactory)
                        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                val trackSelector =
                    androidx.media3.exoplayer.trackselection.DefaultTrackSelector(context).apply {
                        parameters =
                            buildUponParameters()
                                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                                .setMaxVideoSize(1080, 1920)
                                .build()
                    }
                ExoPlayer
                    .Builder(context)
                    .setWakeMode(C.WAKE_MODE_NONE)
                    .setTrackSelector(trackSelector)
                    .setLoadControl(
                        DefaultLoadControl
                            .Builder()
                            .setBufferDurationsMs(1_500, 5_000, 150, 500)
                            .setPrioritizeTimeOverSizeThresholds(false)
                            .build(),
                    ).setMediaSourceFactory(
                        DefaultMediaSourceFactory(cacheDataSourceFactory),
                    ).build()
                    .apply {
                        volume = 0f
                        repeatMode = Player.REPEAT_MODE_ONE
                        videoScalingMode = C.VIDEO_SCALING_MODE_DEFAULT
                    }
            }
        }

    var lastLoggedSize by remember(resolvedUrl) { mutableStateOf<Pair<Int, Int>?>(null) }
    var surfaceHasFirstFrame by remember(url) { mutableStateOf(false) }

    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var isLifecycleStarted by remember(lifecycleOwner) {
        mutableStateOf(
            lifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED),
        )
    }

    val playerListener =
        remember(resolvedUrl) {
            object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    super.onVideoSizeChanged(videoSize)
                    if (videoSize.width != 0 && videoSize.height != 0) {
                        val sizePair = videoSize.width to videoSize.height
                        if (lastLoggedSize != sizePair) {
                            lastLoggedSize = sizePair
                            Logger.d("MediaPlayerView", "Video size changed: ${videoSize.width} / ${videoSize.height}")
                        }
                        val h = (videoSize.width.toFloat() / videoSize.height) * screenSize.hPX
                        widthPx = h.roundToInt()
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    super.onIsPlayingChanged(isPlaying)
                    keepScreenOn = isPlaying
                }

                override fun onRenderedFirstFrame() {
                    surfaceHasFirstFrame = true
                    if (useSharedHost) AnimatedArtworkPlayerHost.markFirstFrameRendered()
                    currentOnFirstFrame()
                }
            }
        }

    DisposableEffect(exoPlayer, playerListener) {
        exoPlayer.addListener(playerListener)
        keepScreenOn = exoPlayer.isPlaying
        onDispose {
            exoPlayer.removeListener(playerListener)
            keepScreenOn = false
        }
    }

    var activeSessionId by remember { mutableStateOf<Long?>(null) }

    // Bind media and lifecycle for shared host vs standalone view.
    // Guarded by Lifecycle.State.STARTED so background track changes while the screen is off
    // never re-arm or start a hardware video MediaCodec; ON_START below re-attaches currentUrl.
    if (useSharedHost) {
        LaunchedEffect(url, hostPlayerGeneration) {
            val isStarted =
                lifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
            if (isStarted) {
                AnimatedArtworkPlayerHost.onAppStarted()
                AnimatedArtworkPlayerHost.attach(
                    context = context,
                    canvasCache = canvasCache,
                    preloader = preloader,
                    url = url,
                    onDefinitiveUrlFailure = { failedUrl -> currentOnDefinitiveFailure(failedUrl) },
                )
                activeSessionId = AnimatedArtworkPlayerHost.currentAttachSessionId()
            }
        }
        DisposableEffect(Unit) {
            onDispose {
                AnimatedArtworkPlayerHost.detach(activeSessionId)
            }
        }
    } else {
        LaunchedEffect(resolvedUrl) {
            val isStarted =
                lifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
            if (isStarted && resolvedUrl.isNotBlank()) {
                exoPlayer.setMediaItem(MediaItem.fromUri(resolvedUrl))
                exoPlayer.prepare()
                exoPlayer.playWhenReady = true
                exoPlayer.repeatMode = Player.REPEAT_MODE_ONE
            }
        }
        DisposableEffect(exoPlayer) {
            onDispose {
                exoPlayer.stop()
                exoPlayer.clearMediaItems()
                exoPlayer.clearVideoSurface()
                exoPlayer.release()
            }
        }
    }

    // Release video MediaCodec strictly on ON_STOP (unmounting PlayerSurface so TextureView detaches
    // cleanly) and remount + re-attach the latest URL on ON_START (including background track changes).
    DisposableEffect(lifecycleOwner, exoPlayer, useSharedHost) {
        val observer =
            androidx.lifecycle.LifecycleEventObserver { _, event ->
                when (event) {
                    androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                        isLifecycleStarted = false
                        surfaceHasFirstFrame = false
                        keepScreenOn = false
                        currentOnSurfaceReset()
                        if (!useSharedHost) {
                            exoPlayer.playWhenReady = false
                            exoPlayer.stop()
                            exoPlayer.clearMediaItems()
                        }
                    }
                    androidx.lifecycle.Lifecycle.Event.ON_START -> {
                        surfaceHasFirstFrame = false
                        isLifecycleStarted = true
                        if (useSharedHost) {
                            AnimatedArtworkPlayerHost.onAppStarted()
                            val latestUrl = currentUrl
                            if (com.maxrave.domain.data.player.AnimatedArtworkLifecyclePolicy.shouldReattachOnStart(
                                    isAppForeground = true,
                                    url = latestUrl,
                                )
                            ) {
                                AnimatedArtworkPlayerHost.attach(
                                    context = context,
                                    canvasCache = canvasCache,
                                    preloader = preloader,
                                    url = latestUrl,
                                    onDefinitiveUrlFailure = { failedUrl -> currentOnDefinitiveFailure(failedUrl) },
                                )
                                activeSessionId = AnimatedArtworkPlayerHost.currentAttachSessionId()
                            }
                        } else {
                            val latestResolved = currentResolvedUrl
                            if (latestResolved.isNotBlank()) {
                                exoPlayer.setMediaItem(MediaItem.fromUri(latestResolved))
                                exoPlayer.prepare()
                                exoPlayer.playWhenReady = true
                            }
                        }
                    }
                    else -> Unit
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    if (keepScreenOn) {
        KeepScreenOn()
    }

    val presentationState = rememberPresentationState(exoPlayer)
    // Media3 lifts coverSurface on EVENT_RENDERED_FIRST_FRAME; also re-signal on re-attach
    // (e.g. returning from Lyrics/Queue tab in Apple Music) when the surface is already uncovered.
    LaunchedEffect(url, isLifecycleStarted, presentationState.coverSurface, presentationState.videoSizeDp, hostPlayerGeneration) {
        if (isLifecycleStarted && !presentationState.coverSurface && presentationState.videoSizeDp != null) {
            surfaceHasFirstFrame = true
            if (useSharedHost) AnimatedArtworkPlayerHost.markFirstFrameRendered()
            currentOnFirstFrame()
        }
    }
    val surfaceAlpha = if (showBlackShutter || surfaceHasFirstFrame) 1f else 0f
    if (cropToBounds) {
        // Center scale-to-cover (ContentScale.Crop) into whatever frame the caller gives us.
        // TextureView honors Compose alpha, clipping, and HorizontalPager translation without
        // punching a black hole through the static poster underneath before the first frame.
        Box(modifier = modifier.graphicsLayer { clip = true }) {
            if (isLifecycleStarted) {
                PlayerSurface(
                    player = exoPlayer,
                    surfaceType = SURFACE_TYPE_TEXTURE_VIEW,
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .alpha(surfaceAlpha)
                            .resizeWithContentScale(
                                contentScale = ContentScale.Crop,
                                sourceSizeDp = presentationState.videoSizeDp,
                            ),
                )
            }

            if (showBlackShutter && (!isLifecycleStarted || presentationState.coverSurface)) {
                // Cover the surface that is being prepared with a shutter
                Box(Modifier.matchParentSize().background(Color.Black))
            }
        }
    } else {
        Box(modifier = modifier.graphicsLayer { clip = true }) {
            if (isLifecycleStarted) {
                PlayerSurface(
                    player = exoPlayer,
                    surfaceType = SURFACE_TYPE_TEXTURE_VIEW,
                    modifier =
                        Modifier
                            .fillMaxHeight()
                            .width(with(density) { widthPx.toDp() })
                            .align(Alignment.Center)
                            .alpha(surfaceAlpha),
                )
            }

            if (showBlackShutter && (!isLifecycleStarted || presentationState.coverSurface)) {
                // Cover the surface that is being prepared with a shutter
                Box(Modifier.background(Color.Black))
            }
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun AnimatedArtworkHostWarmupEffect(
    isOpen: Boolean,
    url: String?,
) {
    val context = LocalContext.current
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var isForeground by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
    }

    // Root ON_STOP / ON_START observer: active even while NowPlayingScreen is closed so
    // backgrounding or turning off the screen always stops the player to STATE_IDLE (0 FPS).
    DisposableEffect(lifecycleOwner) {
        val observer =
            androidx.lifecycle.LifecycleEventObserver { _, event ->
                when (event) {
                    androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                        isForeground = false
                        AnimatedArtworkPlayerHost.suspendToIdle()
                    }
                    androidx.lifecycle.Lifecycle.Event.ON_START -> {
                        isForeground = true
                        AnimatedArtworkPlayerHost.onAppStarted()
                    }
                    else -> Unit
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(isOpen, isForeground, url) {
        if (isOpen || !isForeground || url.isNullOrBlank()) return@LaunchedEffect
        val koin = org.koin.mp.KoinPlatform.getKoin()
        val preloader = koin.getOrNull<com.maxrave.domain.repository.AnimatedArtworkPreloader>()
        // Brief breather on track change so cached pre-arming never competes with audio startup
        // during rapid skips; only pre-arm when the video bytes are already in CANVAS_CACHE.
        kotlinx.coroutines.delay(450L)
        if (preloader?.isUrlCached(url) != true) return@LaunchedEffect
        val cache = koin.getOrNull<SimpleCache>(named(Config.CANVAS_CACHE)) ?: return@LaunchedEffect
        AnimatedArtworkPlayerHost.warmup(
            context = context,
            canvasCache = cache,
            preloader = preloader,
            url = url,
        )
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
fun pauseAnimatedArtworkHost() {
    AnimatedArtworkPlayerHost.pauseAndDetach()
}

@androidx.annotation.OptIn(UnstableApi::class)
fun suspendAnimatedArtworkHost() {
    AnimatedArtworkPlayerHost.suspendToIdle()
}

@androidx.annotation.OptIn(UnstableApi::class)
fun isAnimatedArtworkHostReady(url: String?): Boolean {
    val preloader =
        runCatching {
            org.koin.mp.KoinPlatform
                .getKoin()
                .getOrNull<com.maxrave.domain.repository.AnimatedArtworkPreloader>()
        }.getOrNull()
    return AnimatedArtworkPlayerHost.isReadyForUrl(url, preloader)
}

/**
 * Extracts a lightweight first-frame poster for a Spotify Canvas `.mp4` directly from
 * `CANVAS_CACHE` (read-only, zero write-lock contention with ExoPlayer/preloader) with
 * automatic HTTP range fallback if only a prefix is cached. Must be called off the Main Thread.
 */
@androidx.annotation.OptIn(UnstableApi::class)
fun extractSpotifyCanvasStillFrame(url: String): androidx.compose.ui.graphics.ImageBitmap? {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return null
    val koin = runCatching { org.koin.mp.KoinPlatform.getKoin() }.getOrNull() ?: return null
    val preloader = koin.getOrNull<com.maxrave.domain.repository.AnimatedArtworkPreloader>()
    val resolved = preloader?.resolvePlaybackUrl(trimmed) ?: trimmed
    val canvasCache = koin.getOrNull<SimpleCache>(named(Config.CANVAS_CACHE))
    val retriever = android.media.MediaMetadataRetriever()
    return try {
        if (canvasCache != null) {
            val upstreamFactory =
                androidx.media3.datasource.okhttp.OkHttpDataSource
                    .Factory(AnimatedArtworkPlayerHost.resolveHttpClient())
            val readOnlyCacheFactory =
                CacheDataSource
                    .Factory()
                    .setCache(canvasCache)
                    .setCacheWriteDataSinkFactory(null)
                    .setCacheReadDataSourceFactory(FileDataSource.Factory())
                    .setUpstreamDataSourceFactory(upstreamFactory)
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            val knownLength =
                androidx.media3.datasource.cache.ContentMetadata
                    .getContentLength(canvasCache.getContentMetadata(resolved))
            val mediaDataSource =
                object : android.media.MediaDataSource() {
                    private val dataSource = readOnlyCacheFactory.createDataSource()
                    private var currentPos = -1L
                    private var opened = false
                    private var cachedSize = knownLength

                    @Synchronized
                    override fun getSize(): Long {
                        if (cachedSize > 0L) return cachedSize
                        return runCatching {
                            val openedLen =
                                dataSource.open(
                                    androidx.media3.datasource.DataSpec
                                        .Builder()
                                        .setUri(resolved)
                                        .setPosition(0L)
                                        .build(),
                                )
                            opened = true
                            currentPos = 0L
                            if (openedLen != C.LENGTH_UNSET.toLong() && openedLen > 0L) {
                                cachedSize = openedLen
                                openedLen
                            } else {
                                -1L
                            }
                        }.getOrDefault(-1L)
                    }

                    @Synchronized
                    override fun readAt(
                        position: Long,
                        buffer: ByteArray,
                        offset: Int,
                        size: Int,
                    ): Int {
                        if (size <= 0) return 0
                        if (cachedSize > 0L && position >= cachedSize) return -1
                        if (!opened || position != currentPos) {
                            if (opened) {
                                runCatching { dataSource.close() }
                                opened = false
                            }
                            val spec =
                                androidx.media3.datasource.DataSpec
                                    .Builder()
                                    .setUri(resolved)
                                    .setPosition(position)
                                    .build()
                            val remaining = dataSource.open(spec)
                            opened = true
                            currentPos = position
                            if (cachedSize <= 0L && remaining != C.LENGTH_UNSET.toLong() && remaining > 0L) {
                                cachedSize = position + remaining
                            }
                        }
                        val read = dataSource.read(buffer, offset, size)
                        if (read == C.RESULT_END_OF_INPUT) return -1
                        currentPos += read
                        return read
                    }

                    @Synchronized
                    override fun close() {
                        if (opened) {
                            runCatching { dataSource.close() }
                            opened = false
                            currentPos = -1L
                        }
                    }
                }
            retriever.setDataSource(mediaDataSource)
        } else {
            retriever.setDataSource(resolved, emptyMap())
        }
        val bitmap =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    0L,
                    android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    540,
                    960,
                )
            } else {
                retriever.getFrameAtTime(0L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
        bitmap?.asImageBitmap()
    } catch (t: Throwable) {
        Logger.d("MediaPlayerView", "Spotify canvas first-frame extract skipped: ${t.message}")
        null
    } finally {
        runCatching { retriever.release() }
    }
}

/**
 * Aspect ratio (width / height) of the video [playerName] is showing, or null while it has no
 * video size. From [rememberPresentationState], which reads the player's current size before it
 * listens, so a frame composed mid-video gets the right shape at once — the same reason the
 * surface below takes its own ratio from there.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun rememberVideoAspectRatio(playerName: String): Float? {
    val player: Player = koinInject(named(playerName))
    val size = rememberPresentationState(player).videoSizeDp ?: return null
    return if (size.width > 0f && size.height > 0f) size.width / size.height else null
}

@Composable
@androidx.annotation.OptIn(UnstableApi::class)
fun MediaPlayerViewWithSubtitle(
    modifier: Modifier = Modifier,
    context: Context,
    activity: ComponentActivity,
    playerName: String,
    shouldPip: Boolean = false,
    shouldShowSubtitle: Boolean,
    shouldScaleDownSubtitle: Boolean = false,
    isInPipMode: Boolean,
    timelineState: TimeLine,
    lyricsData: Lyrics? = null,
    translatedLyricsData: Lyrics? = null,
    mainTextStyle: TextStyle,
    translatedTextStyle: TextStyle,
) {
    val player: Player = koinInject(named(playerName))

    // Subtitles over the video are lyrics like any other, so they take the same audio-delay
    // correction the lyrics sheet does. timelineState is used for nothing else in this composable,
    // but it is subtracted at each read rather than up front so the parameter keeps meaning "where
    // the player is".
    val lyricsOffsetMs by koinInject<DataStoreManager>().lyricsOffsetMs.collectAsState(0)

    var shouldEnterPipMode by rememberSaveable {
        mutableStateOf(false)
    }

    var showArtwork by rememberSaveable {
        mutableStateOf(false)
    }

    var isPlayerPlaying by remember {
        mutableStateOf(player.isPlaying)
    }

    var artworkUri by rememberSaveable {
        mutableStateOf<String?>(null)
    }

    var currentLineIndex by rememberSaveable {
        mutableIntStateOf(-1)
    }
    var currentTranslatedLineIndex by rememberSaveable {
        mutableIntStateOf(-1)
    }

    LaunchedEffect(key1 = timelineState, key2 = lyricsOffsetMs) {
        val lines = lyricsData?.lines ?: return@LaunchedEffect
        val translatedLines = translatedLyricsData?.lines
        // What the ear is hearing right now, rather than where the player is.
        val nowMs = timelineState.current - lyricsOffsetMs
        if (nowMs > 0L) {
            lines.indices.forEach { i ->
                val sentence = lines[i]
                val startTimeMs = sentence.startTimeMs.toLong()

                // estimate the end time of the current sentence based on the start time of the next sentence
                val endTimeMs =
                    if (i < lines.size - 1) {
                        lines[i + 1].startTimeMs.toLong()
                    } else {
                        // if this is the last sentence, set the end time to be some default value (e.g., 1 minute after the start time)
                        startTimeMs + 60000
                    }
                if (nowMs in startTimeMs..endTimeMs) {
                    currentLineIndex = i
                }
            }
            translatedLines?.indices?.forEach { i ->
                val sentence = translatedLines[i]
                val startTimeMs = sentence.startTimeMs.toLong()

                // estimate the end time of the current sentence based on the start time of the next sentence
                val endTimeMs =
                    if (i < translatedLines.size - 1) {
                        translatedLines[i + 1].startTimeMs.toLong()
                    } else {
                        // if this is the last sentence, set the end time to be some default value (e.g., 1 minute after the start time)
                        startTimeMs + 60000
                    }
                if (nowMs in startTimeMs..endTimeMs) {
                    currentTranslatedLineIndex = i
                }
            }
            if (lines.isNotEmpty() &&
                (
                    nowMs in (
                        0..(
                            lines.getOrNull(0)?.startTimeMs
                                ?: "0"
                        ).toLong()
                    )
                )
            ) {
                currentLineIndex = -1
                currentTranslatedLineIndex = -1
            }
        } else {
            currentLineIndex = -1
            currentTranslatedLineIndex = -1
        }
    }

    val playerListener =
        remember {
            object : Player.Listener {
                override fun onMediaItemTransition(
                    mediaItem: MediaItem?,
                    reason: Int,
                ) {
                    super.onMediaItemTransition(mediaItem, reason)
                    artworkUri = mediaItem?.mediaMetadata?.artworkUri?.toString()
                }

                override fun onTracksChanged(tracks: Tracks) {
                    super.onTracksChanged(tracks)
                    val hasVideoTrack =
                        tracks.groups.any { group ->
                            (0 until group.length).any { idx ->
                                group.getTrackFormat(idx).sampleMimeType?.contains("video") == true
                            }
                        }
                    showArtwork = !hasVideoTrack
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    super.onIsPlayingChanged(isPlaying)
                    isPlayerPlaying = isPlaying
                    shouldEnterPipMode = isPlaying && shouldPip
                }
            }
        }

    DisposableEffect(Unit) {
        shouldEnterPipMode = shouldPip
        onDispose {
            shouldEnterPipMode = false
            player.removeListener(playerListener)
            Logger.w("MediaPlayerView", "Disposing ExoPlayer")
            if (shouldPip && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val builder = PictureInPictureParams.Builder()

                // Add autoEnterEnabled for versions S and up
                builder.setAutoEnterEnabled(false)
                activity.setPictureInPictureParams(builder.build())
            }
        }
    }
    LaunchedEffect(player) {
        // Same reason as the aspect ratio below: a view composed mid-song (Now Playing reopened,
        // fullscreen) hears no track or item change, so start from what the player already has.
        isPlayerPlaying = player.isPlaying
        playerListener.onTracksChanged(player.currentTracks)
        artworkUri = player.currentMediaItem?.mediaMetadata?.artworkUri?.toString()
        player.addListener(playerListener)
        (player as? ExoPlayer)?.videoScalingMode = C.VIDEO_SCALING_MODE_DEFAULT
    }

    val presentationState = rememberPresentationState(player)

    LaunchedEffect(shouldEnterPipMode) {
        Logger.w("MediaPlayerView", "shouldEnterPipMode: $shouldEnterPipMode")
    }

    if (shouldPip && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
        val currentShouldEnterPipMode by rememberUpdatedState(newValue = shouldEnterPipMode)
        DisposableEffect(context) {
            val onUserLeaveBehavior =
                Runnable {
                    if (currentShouldEnterPipMode) {
                        activity.enterPictureInPictureMode(PictureInPictureParams.Builder().build())
                    }
                }
            activity.addOnUserLeaveHintListener(
                onUserLeaveBehavior,
            )
            onDispose {
                activity.removeOnUserLeaveHintListener(
                    onUserLeaveBehavior,
                )
            }
        }
    }

    val videoLifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var isVideoLifecycleStarted by remember {
        mutableStateOf(
            videoLifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED),
        )
    }
    DisposableEffect(videoLifecycleOwner, player, activity) {
        val observer =
            androidx.lifecycle.LifecycleEventObserver { _, event ->
                when (event) {
                    androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                        if (activity?.isChangingConfigurations != true) {
                            isVideoLifecycleStarted = false
                            runCatching { player.clearVideoSurface() }
                        }
                    }
                    androidx.lifecycle.Lifecycle.Event.ON_START -> {
                        isVideoLifecycleStarted = true
                    }
                    else -> Unit
                }
            }
        videoLifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            videoLifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    Box(
        modifier =
            modifier
                .then(
                    if (shouldPip && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        Modifier.onGloballyPositioned { layoutCoordinates ->
                            val builder = PictureInPictureParams.Builder()

                            // Add autoEnterEnabled for versions S and up
                            builder.setAutoEnterEnabled(shouldEnterPipMode)
                            activity?.setPictureInPictureParams(builder.build())
                        }
                    } else {
                        Modifier
                    },
                ),
        contentAlignment = Alignment.Center,
    ) {
        if (isPlayerPlaying && isVideoLifecycleStarted) {
            KeepScreenOn()
        }
        Crossfade(showArtwork || !isVideoLifecycleStarted) {
            if (it) {
                AsyncImage(
                    model =
                        ImageRequest
                            .Builder(LocalContext.current)
                            .data(
                                artworkUri,
                            ).diskCachePolicy(CachePolicy.ENABLED)
                            .diskCacheKey(
                                artworkUri,
                            ).crossfade(550)
                            .build(),
                    contentDescription = null,
                    contentScale = ContentScale.FillHeight,
                    modifier =
                        Modifier
                            .fillMaxHeight()
                            .align(Alignment.Center),
                )
            } else {
                PlayerSurface(
                    player = player,
                    surfaceType = SURFACE_TYPE_SURFACE_VIEW,
                    modifier =
                        Modifier
                            .wrapContentSize()
                            // The size the player already has, not a listener waiting for a change:
                            // the Full build's session player is a CastPlayer, which only reports a
                            // size that differs from its last one, so a view composed mid-video
                            // (Now Playing reopened after fullscreen) never heard it and sat at 16:9.
                            .aspectRatio(
                                presentationState.videoSizeDp
                                    ?.takeIf { size -> size.width > 0f && size.height > 0f }
                                    ?.let { size -> size.width / size.height }
                                    ?: (16f / 9f),
                            )
                            .align(Alignment.Center),
                )

                if (presentationState.coverSurface) {
                    // Cover the surface that is being prepared with a shutter
                    Box(Modifier.background(Color.Black))
                }
            }
        }
        if (lyricsData != null && shouldShowSubtitle) {
            Crossfade(
                currentLineIndex != -1,
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxSize(),
            ) {
                val lines = lyricsData.lines ?: return@Crossfade
                if (it) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .fillMaxHeight()
                            .padding(bottom = if (isInPipMode || shouldScaleDownSubtitle) 10.dp else 40.dp)
                            .align(Alignment.BottomCenter),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        Box(Modifier.fillMaxWidth(0.7f)) {
                            Column(
                                Modifier.align(Alignment.BottomCenter),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text =
                                        lines
                                            .getOrNull(currentLineIndex)
                                            ?.words
                                            ?.replace(RICH_SYNC_TIMESTAMP_REGEX, "")
                                            ?.trim()
                                            ?: return@Crossfade,
                                    style =
                                        mainTextStyle
                                            .let {
                                                if (isInPipMode || shouldScaleDownSubtitle) {
                                                    it.copy(fontSize = it.fontSize * 0.8f)
                                                } else {
                                                    it
                                                }
                                            },
                                    color = Color.White,
                                    textAlign = TextAlign.Center,
                                    modifier =
                                        Modifier
                                            .padding(4.dp)
                                            .background(Color.Black.copy(alpha = 0.5f))
                                            .wrapContentWidth(),
                                )
                                Crossfade(translatedLyricsData?.lines != null, label = "") { translate ->
                                    val translateLines = translatedLyricsData?.lines ?: return@Crossfade
                                    if (translate) {
                                        Text(
                                            text =
                                                translateLines
                                                    .getOrNull(
                                                        currentTranslatedLineIndex,
                                                    )?.words
                                                    ?.replace(RICH_SYNC_TIMESTAMP_REGEX, "")
                                                    ?.trim()
                                                    ?: return@Crossfade,
                                            style =
                                                translatedTextStyle.let {
                                                    if (isInPipMode || shouldScaleDownSubtitle) {
                                                        it.copy(fontSize = it.fontSize * 0.8f)
                                                    } else {
                                                        it
                                                    }
                                                },
                                            color = Color.Yellow,
                                            textAlign = TextAlign.Center,
                                            modifier =
                                                Modifier
                                                    .background(Color.Black.copy(alpha = 0.5f))
                                                    .wrapContentWidth(),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}