package com.maxrave.domain.repository

/**
 * Background disk-cache preloader for animated artwork (Apple Music HLS `.m3u8` and Spotify Canvas
 * `.mp4`). Operates strictly on `Dispatchers.IO` with zero `ExoPlayer` / `MediaCodec` usage so
 * closed-player CPU, GPU, and battery overhead remains zero.
 */
interface AnimatedArtworkPreloader {
    /**
     * Warm [url] into the bounded `CANVAS_CACHE` on `Dispatchers.IO`.
     *
     * @param lowPriority true for optional next-track prefetch (runs only on unmetered Wi-Fi and
     * yields to active-track prefetch).
     * @param onDefinitiveUrlFailure invoked if the server responds with HTTP 403, 404, or 410 so
     * callers can invalidate a stale Room URL and retry once cleanly.
     */
    fun prefetch(
        url: String,
        lowPriority: Boolean = false,
        onDefinitiveUrlFailure: (String) -> Unit = {},
    )

    /** Cancel in-flight prefetch work (for a specific [url] or all if null). */
    fun cancelPrefetch(url: String? = null)

    /**
     * Return the exact playback URL that was prefetched into `CANVAS_CACHE` for [url].
     * For Apple Music master playlists, returns the selected media-playlist rendition URL so
     * `ExoPlayer` hits the exact same cache key with zero wasted prefetch.
     */
    fun resolvePlaybackUrl(url: String): String = url

    /** True when the active network is online and unmetered (e.g. Wi-Fi). */
    fun isUnmeteredNetwork(): Boolean = false

    /** True when [url] (or its selected HLS rendition) already has bytes cached in `CANVAS_CACHE`. */
    fun isUrlCached(url: String): Boolean = false

    /** Evict any cached entries associated with [url] after a definitive HTTP failure. */
    fun evictCachedUrl(url: String) = Unit

    /** Pre-open the bounded `CANVAS_CACHE` on `Dispatchers.IO` so cold-start UI never blocks. */
    fun warmCacheAsync() = Unit
}

object NoOpAnimatedArtworkPreloader : AnimatedArtworkPreloader {
    override fun prefetch(
        url: String,
        lowPriority: Boolean,
        onDefinitiveUrlFailure: (String) -> Unit,
    ) = Unit

    override fun cancelPrefetch(url: String?) = Unit
}
