package com.maxrave.media3.cache

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.maxrave.common.NetworkCoordinator
import com.maxrave.domain.data.player.AnimatedArtworkPreloaderPolicy
import com.maxrave.domain.repository.AnimatedArtworkPreloader
import com.maxrave.logger.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "AnimatedArtworkPreloader"

/**
 * Pure-IO disk-cache preloader for Apple Music HLS (`.m3u8`) and Spotify Canvas (`.mp4`).
 *
 * Uses the exact same `CANVAS_CACHE` [SimpleCache] and default URI cache keys as
 * `AnimatedArtworkPlayerHost`, guaranteeing 100% cache alignment with zero `MediaCodec` or
 * `ExoPlayer` allocation while `NowPlayingScreen` is closed.
 */
@OptIn(UnstableApi::class)
class AnimatedArtworkPreloaderImpl(
    private val context: Context,
    private val canvasCacheProvider: () -> SimpleCache,
    private val httpClient: OkHttpClient,
) : AnimatedArtworkPreloader {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var activeUrl: String? = null

    @Volatile
    private var lowPriorityJob: Job? = null

    @Volatile
    private var lowPriorityUrl: String? = null

    /** Maps master HLS URLs to the deterministic media-playlist rendition prefetched into disk. */
    private val resolvedRenditions = ConcurrentHashMap<String, String>()

    /** Lazily instantiated on Dispatchers.IO via [warmCacheAsync] or first prefetch. */
    private val cacheLock = Any()

    @Volatile
    private var cachedDataSourceFactory: CacheDataSource.Factory? = null

    private fun ensureCacheDataSourceFactory(): CacheDataSource.Factory {
        cachedDataSourceFactory?.let { return it }
        return synchronized(cacheLock) {
            cachedDataSourceFactory?.let { return@synchronized it }
            val cache = canvasCacheProvider()
            val cacheSink = CacheDataSink.Factory().setCache(cache)
            val upstreamFactory = OkHttpDataSource.Factory(httpClient)
            val factory =
                CacheDataSource
                    .Factory()
                    .setCache(cache)
                    .setCacheWriteDataSinkFactory(cacheSink)
                    .setCacheReadDataSourceFactory(FileDataSource.Factory())
                    .setUpstreamDataSourceFactory(upstreamFactory)
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            cachedDataSourceFactory = factory
            factory
        }
    }

    override fun warmCacheAsync() {
        scope.launch {
            runCatching { ensureCacheDataSourceFactory() }
                .onFailure { Logger.w(TAG, "CANVAS_CACHE warm-open failed: ${it.message}") }
        }
    }

    override fun isUnmeteredNetwork(): Boolean {
        if (!NetworkCoordinator.isOnline) return false
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    override fun resolvePlaybackUrl(url: String): String = resolvedRenditions[url] ?: url

    override fun isUrlCached(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        // Only inspect cache if already warmed off the Main Thread; never block UI thread opening SimpleCache.
        if (cachedDataSourceFactory == null) return false
        val resolved = resolvePlaybackUrl(trimmed)
        return runCatching {
            val cache = canvasCacheProvider()
            cache.getCachedBytes(resolved, 0L, 1L) > 0L ||
                (resolved != trimmed && cache.getCachedBytes(trimmed, 0L, 1L) > 0L)
        }.getOrDefault(false)
    }

    override fun prefetch(
        url: String,
        lowPriority: Boolean,
        onDefinitiveUrlFailure: (String) -> Unit,
    ) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return
        if (!NetworkCoordinator.isOnline) return
        if (lowPriority && !isUnmeteredNetwork()) return

        if (lowPriority) {
            if (lowPriorityUrl == trimmed && lowPriorityJob?.isActive == true) return
            if (activeUrl == trimmed) return
            lowPriorityJob?.cancel()
            lowPriorityUrl = trimmed
            lowPriorityJob =
                scope.launch {
                    runPrefetch(trimmed, onDefinitiveUrlFailure)
                }
        } else {
            if (activeUrl == trimmed && activeJob?.isActive == true) return
            activeJob?.cancel()
            activeUrl = trimmed
            activeJob =
                scope.launch {
                    runPrefetch(trimmed, onDefinitiveUrlFailure)
                }
        }
    }

    override fun cancelPrefetch(url: String?) {
        if (url == null) {
            activeJob?.cancel()
            activeJob = null
            activeUrl = null
            lowPriorityJob?.cancel()
            lowPriorityJob = null
            lowPriorityUrl = null
            return
        }
        if (activeUrl == url) {
            activeJob?.cancel()
            activeJob = null
            activeUrl = null
        }
        if (lowPriorityUrl == url) {
            lowPriorityJob?.cancel()
            lowPriorityJob = null
            lowPriorityUrl = null
        }
    }

    override fun evictCachedUrl(url: String) {
        val resolved = resolvedRenditions.remove(url)
        scope.launch {
            runCatching {
                val cache = canvasCacheProvider()
                cache.removeResource(url)
                if (resolved != null && resolved != url) {
                    cache.removeResource(resolved)
                }
            }
        }
    }

    private fun runPrefetch(
        url: String,
        onDefinitiveUrlFailure: (String) -> Unit,
    ) {
        try {
            val factory = ensureCacheDataSourceFactory()
            if (AnimatedArtworkPreloaderPolicy.isHlsUrl(url)) {
                prefetchHls(factory, url)
            } else {
                prefetchMp4(factory, url)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (AnimatedArtworkPreloaderPolicy.isDefinitiveHttpFailure(e.responseCode)) {
                Logger.w(TAG, "Definitive HTTP ${e.responseCode} prefetching $url — evicting cache")
                evictCachedUrl(url)
                onDefinitiveUrlFailure(url)
            } else {
                Logger.d(TAG, "Transient HTTP ${e.responseCode} prefetching $url")
            }
        } catch (t: Throwable) {
            val httpCause = findHttpStatusException(t)
            if (httpCause != null && AnimatedArtworkPreloaderPolicy.isDefinitiveHttpFailure(httpCause.responseCode)) {
                Logger.w(TAG, "Definitive HTTP ${httpCause.responseCode} prefetching $url — evicting cache")
                evictCachedUrl(url)
                onDefinitiveUrlFailure(url)
            } else {
                Logger.d(TAG, "Prefetch skipped/failed for $url: ${t.message}")
            }
        }
    }

    private fun prefetchHls(
        factory: CacheDataSource.Factory,
        originalUrl: String,
    ) {
        val initialText = readAndCacheText(factory, originalUrl) ?: return
        val selectedRendition =
            AnimatedArtworkPreloaderPolicy.selectBestHlsRendition(
                masterUrl = originalUrl,
                playlistText = initialText,
            )
        val mediaPlaylistUrl: String
        val mediaPlaylistText: String
        if (selectedRendition != null) {
            resolvedRenditions[originalUrl] = selectedRendition
            mediaPlaylistUrl = selectedRendition
            mediaPlaylistText = readAndCacheText(factory, selectedRendition) ?: return
        } else {
            mediaPlaylistUrl = originalUrl
            mediaPlaylistText = initialText
        }

        val urisToWarm =
            AnimatedArtworkPreloaderPolicy.extractMediaPlaylistPrefetchUris(
                mediaPlaylistUrl = mediaPlaylistUrl,
                playlistText = mediaPlaylistText,
            )
        var remainingBudget = AnimatedArtworkPreloaderPolicy.MAX_HLS_PREFETCH_BYTES
        for (segmentUri in urisToWarm) {
            if (remainingBudget <= 0L) break
            val written = cacheBytesUpTo(factory, segmentUri, remainingBudget)
            remainingBudget -= written
        }
    }

    private fun prefetchMp4(
        factory: CacheDataSource.Factory,
        url: String,
    ) {
        cacheBytesUpTo(factory, url, AnimatedArtworkPreloaderPolicy.MAX_MP4_PREFETCH_BYTES)
    }

    private fun readAndCacheText(
        factory: CacheDataSource.Factory,
        url: String,
    ): String? {
        val dataSource = factory.createDataSource()
        val dataSpec = DataSpec(Uri.parse(url))
        val out = ByteArrayOutputStream(4096)
        val buffer = ByteArray(4096)
        var total = 0
        try {
            dataSource.open(dataSpec)
            while (total < 256 * 1024) {
                val read = dataSource.read(buffer, 0, buffer.size)
                if (read <= 0) break
                out.write(buffer, 0, read)
                total += read
            }
        } finally {
            runCatching { dataSource.close() }
        }
        return out.toByteArray().decodeToString().takeIf { it.isNotBlank() }
    }

    private fun cacheBytesUpTo(
        factory: CacheDataSource.Factory,
        url: String,
        maxBytes: Long,
    ): Long {
        if (maxBytes <= 0L) return 0L
        val dataSource = factory.createDataSource()
        val dataSpec =
            DataSpec
                .Builder()
                .setUri(Uri.parse(url))
                .setPosition(0L)
                .setLength(maxBytes)
                .build()
        var bytesCached = 0L
        val writer =
            CacheWriter(
                dataSource,
                dataSpec,
                ByteArray(32 * 1024),
            ) { _, cached, _ ->
                bytesCached = cached
            }
        writer.cache()
        return bytesCached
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
