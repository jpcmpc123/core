package com.maxrave.media3.ui

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import androidx.annotation.OptIn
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
import com.maxrave.domain.data.player.AnimatedArtworkPreloaderPolicy
import com.maxrave.domain.repository.AnimatedArtworkPreloader
import com.maxrave.logger.Logger
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

private const val TAG = "AnimatedArtworkHost"

/**
 * Single reusable mute [ExoPlayer] host shared by Apple Music Animated Artwork (`.m3u8`) and
 * Spotify Canvas (`.mp4`) inside `NowPlayingScreen`.
 *
 * Lifecycle guarantees:
 * - Closed `NowPlayingScreen` or `ON_STOP`: [suspendToIdle] transitions to `STATE_IDLE`, clears
 *   the video surface, and decodes zero frames (0% MediaCodec / GPU / battery overhead).
 * - MiniPlayer tap / expand gesture: [warmup] calls `prepare()` with `playWhenReady = false`
 *   reading directly from `CANVAS_CACHE` without decoding frames before a `Surface` attaches.
 * - Tab switches inside `NowPlayingScreen` (`MAIN <-> LYRICS <-> QUEUE`): [detach] pauses
 *   without releasing `ExoPlayer`, so returning to `MAIN` resumes immediately.
 * - Memory pressure (`onTrimMemory`): safely releases `ExoPlayer` and recreates it on demand.
 */
@OptIn(UnstableApi::class)
object AnimatedArtworkPlayerHost {
    private val sharedHttpClient: OkHttpClient by lazy {
        OkHttpClient
            .Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    private var player: ExoPlayer? = null
    private var appContext: Context? = null
    private var trimCallback: ComponentCallbacks2? = null
    private var activePreloader: AnimatedArtworkPreloader? = null

    private var currentOriginalUrl: String? = null
    private var currentPlaybackUrl: String? = null
    private var lastLoggedSizeKey: String? = null

    @Volatile
    private var failureCallback: ((String) -> Unit)? = null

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
        val upstreamFactory = DefaultDataSource.Factory(applicationContext, OkHttpDataSource.Factory(sharedHttpClient))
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
            }
    }

    /**
     * Prepare [url] from `CANVAS_CACHE` without decoding frames (`playWhenReady = false`) so the
     * first frame is ready as soon as `NowPlayingScreen`'s `Surface` attaches.
     */
    fun warmup(
        context: Context,
        canvasCache: SimpleCache,
        preloader: AnimatedArtworkPreloader?,
        url: String,
    ) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return
        activePreloader = preloader
        val resolvedUrl = preloader?.resolvePlaybackUrl(trimmed) ?: trimmed
        val exo = getOrCreatePlayer(context, canvasCache)

        val sameMedia = currentPlaybackUrl == resolvedUrl && exo.playbackState != Player.STATE_IDLE
        if (sameMedia) return

        val urlChanged = currentPlaybackUrl != null && currentPlaybackUrl != resolvedUrl
        if (urlChanged) {
            exo.playWhenReady = false
            exo.stop()
            exo.clearVideoSurface()
        }
        currentOriginalUrl = trimmed
        currentPlaybackUrl = resolvedUrl
        exo.playWhenReady = false
        exo.setMediaItem(MediaItem.fromUri(resolvedUrl))
        exo.prepare()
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
        val exo = getOrCreatePlayer(context, canvasCache)
        failureCallback = onDefinitiveUrlFailure
        isAttached = true
        warmup(context, canvasCache, preloader, url)
        exo.playWhenReady = true
        return exo
    }

    /**
     * Called when `MediaPlayerView` leaves composition while `NowPlayingScreen` stays open
     * (e.g. Apple Music `MAIN -> LYRICS/QUEUE` tab switch): pauses decoding without releasing.
     */
    fun detach() {
        isAttached = false
        player?.playWhenReady = false
    }

    /**
     * Called when `NowPlayingScreen` closes or the app enters `ON_STOP`: stops decoding completely
     * (`STATE_IDLE`, detached surface) so background CPU/GPU/battery overhead is zero.
     */
    fun suspendToIdle() {
        isAttached = false
        failureCallback = null
        player?.let { exo ->
            exo.playWhenReady = false
            if (exo.playbackState != Player.STATE_IDLE) {
                exo.stop()
            }
            exo.clearVideoSurface()
        }
    }

    /**
     * Full release (called on `onTrimMemory` under memory pressure). Recreated cleanly on demand.
     */
    fun release() {
        isAttached = false
        failureCallback = null
        currentOriginalUrl = null
        currentPlaybackUrl = null
        lastLoggedSizeKey = null
        player?.let { exo ->
            exo.removeListener(hostListener)
            exo.release()
        }
        player = null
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
