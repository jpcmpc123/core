package com.maxrave.media3.ui

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.maxrave.common.Config
import com.maxrave.domain.data.player.AnimatedArtworkLifecyclePolicy
import com.maxrave.domain.data.player.AnimatedArtworkPreloaderPolicy
import com.maxrave.domain.repository.AnimatedArtworkPreloader
import com.maxrave.logger.Logger
import okhttp3.OkHttpClient
import org.koin.core.qualifier.named
import org.koin.mp.KoinPlatform
import java.util.concurrent.TimeUnit

private const val TAG = "AnimatedArtworkHost"
private const val TELEMETRY_TAG = "AnimatedArtwork"

/**
 * Single reusable mute [ExoPlayer] host shared by Apple Music Animated Artwork (`.m3u8`) and
 * Spotify Canvas (`.mp4`) inside `NowPlayingScreen`.
 *
 * Lifecycle guarantees:
 * - Closed `NowPlayingScreen` in foreground (`ON_START`): [pauseAndDetach] detaches the `Surface`
 *   and pauses (`playWhenReady = false`) while keeping `STATE_READY` in RAM (0 FPS decoded,
 *   0 GPU/Home scroll overhead, instant ~16-50 ms resume on reopen).
 * - Background / screen off (`ON_STOP`): [suspendToIdle] calls `stop()`, `clearMediaItems()`, and
 *   `clearVideoSurface()` so hardware video `MediaCodec` is strictly released; background track
 *   changes cannot re-arm or start decoding until [onAppStarted] runs on `ON_START`.
 * - Tab switches inside `NowPlayingScreen` (`MAIN <-> LYRICS <-> QUEUE`): [detach] pauses
 *   without releasing `ExoPlayer` and resets the first-frame gate for reliable re-attach reveal.
 * - Memory pressure (`onTrimMemory`): safely releases `ExoPlayer` and recreates it on demand.
 */
@OptIn(UnstableApi::class)
object AnimatedArtworkPlayerHost {
    private val fallbackHttpClient: OkHttpClient by lazy {
        OkHttpClient
            .Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    internal fun resolveHttpClient(): OkHttpClient =
        runCatching {
            KoinPlatform.getKoin().getOrNull<OkHttpClient>(named(Config.MEDIA_OKHTTP_CLIENT))
        }.getOrNull() ?: fallbackHttpClient

    private var player: ExoPlayer? = null
    private var appContext: Context? = null
    private var trimCallback: ComponentCallbacks2? = null
    private var activePreloader: AnimatedArtworkPreloader? = null

    private var currentOriginalUrl: String? = null
    private var currentPlaybackUrl: String? = null
    private var lastLoggedSizeKey: String? = null

    private var attachSessionId: Long = 0L
    private var loggedFirstFrameSessionId: Long = -1L
    private var attachStartedAtMs: Long = 0L
    private var attachWasReady: Boolean = false
    private var attachCacheHit: Boolean = false
    private var transientRetryCount: Int = 0

    /**
     * Incremented whenever the shared [ExoPlayer] is created or released so any mounted
     * `MediaPlayerView` immediately rebinds its `PlayerSurface` to the live player instance.
     */
    var playerGeneration: Int by mutableIntStateOf(0)
        private set

    fun currentAttachSessionId(): Long = attachSessionId

    @Volatile
    private var firstFrameRenderedForAttach: Boolean = false

    @Volatile
    private var failureCallback: ((String) -> Unit)? = null

    @Volatile
    private var isAppForeground: Boolean = true

    @Volatile
    var isAttached: Boolean = false
        private set

    private val hostListener =
        object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val sizeKey = "${currentPlaybackUrl}|${videoSize.width}x${videoSize.height}"
                    if (lastLoggedSizeKey != sizeKey) {
                        lastLoggedSizeKey = sizeKey
                        Logger.d(TAG, "Video size: ${videoSize.width}x${videoSize.height}")
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_READY -> {
                        transientRetryCount = 0
                    }
                    Player.STATE_ENDED -> {
                        if (isAttached && isAppForeground) {
                            player?.let { exo ->
                                exo.repeatMode = Player.REPEAT_MODE_ONE
                                exo.seekTo(0L)
                                exo.playWhenReady = true
                            }
                        }
                    }
                    else -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val httpError = findHttpStatusException(error)
                val failedOriginalUrl = currentOriginalUrl
                if (httpError != null &&
                    failedOriginalUrl != null &&
                    AnimatedArtworkPreloaderPolicy.isDefinitiveHttpFailure(httpError.responseCode)
                ) {
                    Logger.w(TAG, "Definitive HTTP ${httpError.responseCode} playing $failedOriginalUrl")
                    activePreloader?.evictCachedUrl(failedOriginalUrl)
                    failureCallback?.invoke(failedOriginalUrl)
                } else if (isAttached && isAppForeground && currentPlaybackUrl != null && transientRetryCount < 1) {
                    transientRetryCount++
                    Logger.w(TAG, "Retrying animated artwork after transient error: ${error.errorCodeName}")
                    player?.let { exo ->
                        exo.repeatMode = Player.REPEAT_MODE_ONE
                        exo.seekTo(0L)
                        exo.prepare()
                        exo.playWhenReady = true
                    }
                } else {
                    Logger.d(TAG, "Animated artwork playback error: ${error.errorCodeName}")
                }
            }
        }

    fun getOrCreatePlayer(
        context: Context,
        canvasCache: SimpleCache,
    ): ExoPlayer {
        player?.let { return it }
        val applicationContext = context.applicationContext
        appContext = applicationContext
        registerTrimMemoryCallback(applicationContext)

        val cacheSink = CacheDataSink.Factory().setCache(canvasCache)
        val upstreamFactory = DefaultDataSource.Factory(applicationContext, OkHttpDataSource.Factory(resolveHttpClient()))
        val cacheDataSourceFactory =
            CacheDataSource
                .Factory()
                .setCache(canvasCache)
                .setCacheWriteDataSinkFactory(cacheSink)
                .setCacheReadDataSourceFactory(FileDataSource.Factory())
                .setUpstreamDataSourceFactory(upstreamFactory)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        val trackSelector =
            DefaultTrackSelector(applicationContext).apply {
                parameters =
                    buildUponParameters()
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                        .setMaxVideoSize(1080, 1920)
                        .build()
            }

        val loadControl =
            DefaultLoadControl
                .Builder()
                .setBufferDurationsMs(
                    /* minBufferMs = */ 1_500,
                    /* maxBufferMs = */ 5_000,
                    /* bufferForPlaybackMs = */ 150,
                    /* bufferForPlaybackAfterRebufferMs = */ 500,
                ).setPrioritizeTimeOverSizeThresholds(false)
                .build()

        return ExoPlayer
            .Builder(applicationContext)
            .setWakeMode(C.WAKE_MODE_NONE)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(cacheDataSourceFactory))
            .build()
            .apply {
                volume = 0f
                repeatMode = Player.REPEAT_MODE_ONE
                videoScalingMode = C.VIDEO_SCALING_MODE_DEFAULT
                addListener(hostListener)
                player = this
                playerGeneration++
            }
    }

    /** Called on `ON_START` so `warmup` / `attach` are allowed again in foreground. */
    fun onAppStarted() {
        isAppForeground = true
    }

    /**
     * True when the host already has [url] prepared in `STATE_READY` so attaching a `Surface`
     * will deliver the first frame immediately without network or MediaCodec cold-start delay.
     */
    fun isReadyForUrl(
        url: String?,
        preloader: AnimatedArtworkPreloader?,
    ): Boolean {
        val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val exo = player ?: return false
        val resolvedUrl = preloader?.resolvePlaybackUrl(trimmed) ?: trimmed
        return currentPlaybackUrl == resolvedUrl && exo.playbackState == Player.STATE_READY
    }

    private fun prepareMedia(
        context: Context,
        canvasCache: SimpleCache,
        preloader: AnimatedArtworkPreloader?,
        trimmedUrl: String,
        startPlaying: Boolean,
    ): ExoPlayer {
        activePreloader = preloader
        val resolvedUrl = preloader?.resolvePlaybackUrl(trimmedUrl) ?: trimmedUrl
        val exo = getOrCreatePlayer(context, canvasCache)
        exo.repeatMode = Player.REPEAT_MODE_ONE

        val sameMedia = currentPlaybackUrl == resolvedUrl && exo.playbackState != Player.STATE_IDLE
        if (sameMedia) {
            if (startPlaying) {
                if (exo.playbackState == Player.STATE_ENDED) {
                    exo.seekTo(0L)
                }
                exo.playWhenReady = true
            }
            return exo
        }

        val urlChanged = currentPlaybackUrl != null && currentPlaybackUrl != resolvedUrl
        if (urlChanged) {
            exo.playWhenReady = false
            exo.stop()
        }
        firstFrameRenderedForAttach = false
        transientRetryCount = 0
        currentOriginalUrl = trimmedUrl
        currentPlaybackUrl = resolvedUrl
        exo.playWhenReady = startPlaying
        exo.setMediaItem(MediaItem.fromUri(resolvedUrl))
        exo.prepare()
        return exo
    }

    /**
     * Prepare [url] from `CANVAS_CACHE` without decoding frames (`playWhenReady = false`) so the
     * first frame is ready as soon as `NowPlayingScreen`'s `Surface` attaches.
     * No-op while a visible `MediaPlayerView` is attached so background warmup never pauses live playback.
     */
    fun warmup(
        context: Context,
        canvasCache: SimpleCache,
        preloader: AnimatedArtworkPreloader?,
        url: String,
    ) {
        if (isAttached) return
        val trimmed = url.trim()
        if (!AnimatedArtworkLifecyclePolicy.canPrepareOrPlay(isAppForeground, trimmed)) return
        prepareMedia(
            context = context,
            canvasCache = canvasCache,
            preloader = preloader,
            trimmedUrl = trimmed,
            startPlaying = false,
        )
    }

    /**
     * Attach a visible `PlayerSurface` for [url] and start/resume playback.
     */
    fun attach(
        context: Context,
        canvasCache: SimpleCache,
        preloader: AnimatedArtworkPreloader?,
        url: String,
        onDefinitiveUrlFailure: (String) -> Unit,
    ): ExoPlayer {
        val trimmed = url.trim()
        val exo = getOrCreatePlayer(context, canvasCache)
        if (!AnimatedArtworkLifecyclePolicy.canPrepareOrPlay(isAppForeground, trimmed)) {
            exo.playWhenReady = false
            return exo
        }
        val wasReady = isReadyForUrl(trimmed, preloader)
        val cacheHit = wasReady || (preloader?.isUrlCached(trimmed) == true)

        failureCallback = onDefinitiveUrlFailure
        isAttached = true
        firstFrameRenderedForAttach = false
        transientRetryCount = 0
        attachSessionId++
        attachStartedAtMs = SystemClock.elapsedRealtime()
        attachWasReady = wasReady
        attachCacheHit = cacheHit

        val prepared =
            prepareMedia(
                context = context,
                canvasCache = canvasCache,
                preloader = preloader,
                trimmedUrl = trimmed,
                startPlaying = true,
            )
        prepared.repeatMode = Player.REPEAT_MODE_ONE
        if (prepared.playbackState == Player.STATE_ENDED) {
            prepared.seekTo(0L)
        } else if (prepared.playbackState == Player.STATE_IDLE) {
            prepared.prepare()
        }
        prepared.playWhenReady = true
        return prepared
    }

    /**
     * Record first frame rendered for the current attach session and emit one deduplicated
     * telemetry line (`source`, `cacheHit`, `wasReady`, `firstFrameMs`).
     */
    fun markFirstFrameRendered() {
        if (!isAttached) return
        firstFrameRenderedForAttach = true
        val sessionId = attachSessionId
        if (loggedFirstFrameSessionId == sessionId) return
        loggedFirstFrameSessionId = sessionId
        val url = currentOriginalUrl ?: currentPlaybackUrl ?: return
        val elapsedMs = (SystemClock.elapsedRealtime() - attachStartedAtMs).coerceAtLeast(0L)
        val source = AnimatedArtworkPreloaderPolicy.artworkSourceLabel(url)
        Logger.i(
            TELEMETRY_TAG,
            "source=$source cacheHit=$attachCacheHit wasReady=$attachWasReady firstFrameMs=${elapsedMs}ms",
        )
    }

    /**
     * Called when `MediaPlayerView` leaves composition while `NowPlayingScreen` stays open
     * (e.g. Apple Music `MAIN -> LYRICS/QUEUE` tab switch or pager page exit): pauses decoding
     * without releasing and resets the first-frame gate. When [sessionId] is provided, stale
     * `onDispose` calls from a previous page are strictly ignored so they never pause the new track.
     */
    fun detach(sessionId: Long? = null) {
        if (sessionId != null && sessionId != attachSessionId) return
        isAttached = false
        firstFrameRenderedForAttach = false
        player?.playWhenReady = false
    }

    /**
     * Called when `NowPlayingScreen` closes while the app remains in foreground (`ON_START`):
     * detaches the video surface and pauses (`playWhenReady = false`) while preserving
     * `STATE_READY` in RAM (0 FPS decoded, instant reopen).
     */
    fun pauseAndDetach() {
        isAttached = false
        firstFrameRenderedForAttach = false
        failureCallback = null
        player?.let { exo ->
            exo.playWhenReady = false
            exo.clearVideoSurface()
        }
    }

    /**
     * Called when the app enters `ON_STOP` (minimized / screen off): stops decoding completely
     * (`STATE_IDLE`, cleared media items, detached surface) so hardware video `MediaCodec` is
     * strictly released and background CPU/GPU/battery overhead is zero.
     */
    fun suspendToIdle() {
        val wasAttached = isAttached
        isAppForeground = false
        isAttached = false
        firstFrameRenderedForAttach = false
        failureCallback = null
        currentPlaybackUrl = null
        player?.let { exo ->
            exo.playWhenReady = false
            if (exo.playbackState != Player.STATE_IDLE) {
                exo.stop()
            }
            exo.clearMediaItems()
            if (!wasAttached) {
                exo.clearVideoSurface()
            }
        }
    }

    /**
     * Full release (called on `onTrimMemory` under memory pressure). Recreated cleanly on demand.
     */
    fun release() {
        isAttached = false
        firstFrameRenderedForAttach = false
        transientRetryCount = 0
        failureCallback = null
        currentOriginalUrl = null
        currentPlaybackUrl = null
        lastLoggedSizeKey = null
        val hadPlayer = player != null
        player?.let { exo ->
            exo.removeListener(hostListener)
            exo.release()
        }
        player = null
        if (hadPlayer) {
            playerGeneration++
        }
    }

    private fun registerTrimMemoryCallback(context: Context) {
        if (trimCallback != null) return
        val callback =
            object : ComponentCallbacks2 {
                override fun onConfigurationChanged(newConfig: Configuration) = Unit

                @Deprecated("Deprecated in Java")
                override fun onLowMemory() {
                    if (!isAttached) release()
                }

                override fun onTrimMemory(level: Int) {
                    if (!isAttached &&
                        (
                            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                        )
                    ) {
                        Logger.d(TAG, "Releasing idle AnimatedArtwork ExoPlayer on trimMemory(level=$level)")
                        release()
                    }
                }
            }
        trimCallback = callback
        runCatching { context.registerComponentCallbacks(callback) }
    }

    private fun findHttpStatusException(t: Throwable): HttpDataSource.InvalidResponseCodeException? {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is HttpDataSource.InvalidResponseCodeException) return cur
            cur = cur.cause
            depth++
        }
        return null
    }
}
