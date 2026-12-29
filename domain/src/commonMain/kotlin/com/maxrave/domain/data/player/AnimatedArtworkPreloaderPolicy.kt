package com.maxrave.domain.data.player

/**
 * Pure, platform-independent HLS/MP4 animated-artwork preloader policy and playlist parser.
 *
 * Kept free of Android/Media3 types so rendition selection, segment extraction, cache-source
 * gating, and HTTP invalidation rules are unit-tested directly on the JVM.
 */
object AnimatedArtworkPreloaderPolicy {
    const val CANVAS_CACHE_MAX_MB: Int = 64
    const val DEFAULT_MIN_RENDITION_WIDTH_PX: Int = 720
    const val MAX_HLS_PREFETCH_BYTES: Long = 1_536_000L // ~1.5 MB (playlist + init map + 1st segment)
    const val MAX_MP4_PREFETCH_BYTES: Long = 4_194_304L // 4 MB cap for short Spotify Canvas loops

    private val RESOLUTION_REGEX = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE)
    private val BANDWIDTH_REGEX = Regex("""(?:^|,)BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
    private val MAP_URI_REGEX = Regex("""URI="([^"]+)"""")

    fun isHlsUrl(url: String): Boolean = url.contains(".m3u8", ignoreCase = true)

    fun artworkSourceLabel(url: String): String =
        if (isHlsUrl(url)) "apple_music" else "spotify"

    /**
     * Reveal animation duration once `onRenderedFirstFrame` fires on the new `Surface`:
     * - `0 ms` (instant swap, no fade lag) when the host was already in `STATE_READY`.
     * - `150 ms` smooth fade only on first-time network cold-load.
     */
    fun revealFadeDurationMs(wasReady: Boolean): Int = if (wasReady) 0 else 150

    fun isDefinitiveHttpFailure(statusCode: Int): Boolean =
        statusCode == 403 || statusCode == 404 || statusCode == 410

    /**
     * Enforce strict source preferences on the shared `song.canvasUrl` column:
     * - `.m3u8` belongs exclusively to Apple Music Animated Artwork.
     * - non-`.m3u8` (e.g. `.mp4`) belongs exclusively to Spotify Canvas.
     */
    fun isCachedUrlAllowedForPreferences(
        cachedUrl: String?,
        amAnimatedArtworkEnabled: Boolean,
        spotifyCanvasEnabled: Boolean,
    ): Boolean {
        val url = cachedUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return if (isHlsUrl(url)) {
            amAnimatedArtworkEnabled
        } else {
            spotifyCanvasEnabled
        }
    }

    data class HlsRendition(
        val uri: String,
        val width: Int,
        val height: Int,
        val bandwidth: Long,
    )

    /**
     * Parse an HLS master playlist and deterministically select one media-playlist rendition so
     * both the disk preloader and ExoPlayer open the exact same URL/cache key.
     *
     * Prefers the lowest-bandwidth rendition with `width >= minWidthPx` (avoiding 4K/10-bit HEVC
     * bloat), falling back to the highest-resolution rendition when all variants are smaller.
     * Returns `null` if [playlistText] is already a media playlist (no `#EXT-X-STREAM-INF`).
     */
    fun selectBestHlsRendition(
        masterUrl: String,
        playlistText: String,
        minWidthPx: Int = DEFAULT_MIN_RENDITION_WIDTH_PX,
    ): String? {
        val lines = playlistText.lineSequence().map { it.trim() }.toList()
        val renditions = mutableListOf<HlsRendition>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                val resMatch = RESOLUTION_REGEX.find(line)
                val width = resMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                val height = resMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
                val bandwidth =
                    BANDWIDTH_REGEX
                        .find(line)
                        ?.groupValues
                        ?.getOrNull(1)
                        ?.toLongOrNull()
                        ?: Long.MAX_VALUE
                var nextIdx = i + 1
                while (nextIdx < lines.size && (lines[nextIdx].isEmpty() || lines[nextIdx].startsWith("#"))) {
                    nextIdx++
                }
                if (nextIdx < lines.size) {
                    val uri = resolveRelativeUri(masterUrl, lines[nextIdx])
                    renditions.add(HlsRendition(uri = uri, width = width, height = height, bandwidth = bandwidth))
                    i = nextIdx + 1
                    continue
                }
            }
            i++
        }
        if (renditions.isEmpty()) return null

        val meetingMin = renditions.filter { it.width >= minWidthPx }
        val chosen =
            if (meetingMin.isNotEmpty()) {
                meetingMin.minWith(compareBy<HlsRendition> { it.bandwidth }.thenBy { it.width })
            } else {
                renditions.maxWith(compareBy<HlsRendition> { it.width }.thenBy { it.bandwidth })
            }
        return chosen.uri
    }

    /**
     * Extract the init segment (`#EXT-X-MAP:URI="..."`, if present) and the first media segment
     * URI from an HLS media playlist, resolved against [mediaPlaylistUrl].
     */
    fun extractMediaPlaylistPrefetchUris(
        mediaPlaylistUrl: String,
        playlistText: String,
    ): List<String> {
        val result = mutableListOf<String>()
        var initAdded = false
        var firstSegmentAdded = false
        for (rawLine in playlistText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (!initAdded && line.startsWith("#EXT-X-MAP", ignoreCase = true)) {
                val mapUri = MAP_URI_REGEX.find(line)?.groupValues?.getOrNull(1)
                if (!mapUri.isNullOrBlank()) {
                    result.add(resolveRelativeUri(mediaPlaylistUrl, mapUri))
                    initAdded = true
                }
                continue
            }
            if (line.startsWith("#")) continue
            if (!firstSegmentAdded) {
                result.add(resolveRelativeUri(mediaPlaylistUrl, line))
                firstSegmentAdded = true
                break
            }
        }
        return result
    }

    fun resolveRelativeUri(
        baseUrl: String,
        relativeOrAbsolute: String,
    ): String {
        val candidate = relativeOrAbsolute.trim()
        if (candidate.startsWith("http://", ignoreCase = true) ||
            candidate.startsWith("https://", ignoreCase = true)
        ) {
            return candidate
        }
        val cleanBase = baseUrl.substringBefore('#').substringBefore('?')
        if (candidate.startsWith("//")) {
            val scheme = cleanBase.substringBefore("://", "https")
            return "$scheme:$candidate"
        }
        if (candidate.startsWith("/")) {
            val schemeEnd = cleanBase.indexOf("://")
            if (schemeEnd >= 0) {
                val hostEnd = cleanBase.indexOf('/', startIndex = schemeEnd + 3)
                val origin = if (hostEnd >= 0) cleanBase.substring(0, hostEnd) else cleanBase
                return origin + candidate
            }
        }
        val lastSlash = cleanBase.lastIndexOf('/')
        val dir = if (lastSlash >= 0) cleanBase.substring(0, lastSlash + 1) else "$cleanBase/"
        return dir + candidate
    }
}
