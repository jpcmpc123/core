package com.maxrave.data.repository

import com.maxrave.domain.data.player.AnimatedArtworkPreloaderPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CanvasResolutionCacheTest {
    @Test
    fun roomCanvasUrlClassificationSeparatesAppleMusicHlsAndSpotifyMp4() {
        val hlsUrl = "https://mvod.itunes.apple.com/itunes-assets/album/768/prog.m3u8"
        val mp4Url = "https://canvaz.scdn.co/upload/artist/video/canvas.mp4"

        assertTrue(AnimatedArtworkPreloaderPolicy.isHlsUrl(hlsUrl))
        assertFalse(AnimatedArtworkPreloaderPolicy.isHlsUrl(mp4Url))

        // Spotify Canvas path must only accept non-HLS Room hits; AM path only HLS Room hits.
        assertTrue(
            AnimatedArtworkPreloaderPolicy.isCachedUrlAllowedForPreferences(
                cachedUrl = mp4Url,
                amAnimatedArtworkEnabled = false,
                spotifyCanvasEnabled = true,
            ),
        )
        assertFalse(
            AnimatedArtworkPreloaderPolicy.isCachedUrlAllowedForPreferences(
                cachedUrl = mp4Url,
                amAnimatedArtworkEnabled = true,
                spotifyCanvasEnabled = false,
            ),
        )
        assertTrue(
            AnimatedArtworkPreloaderPolicy.isCachedUrlAllowedForPreferences(
                cachedUrl = hlsUrl,
                amAnimatedArtworkEnabled = true,
                spotifyCanvasEnabled = false,
            ),
        )
        assertFalse(
            AnimatedArtworkPreloaderPolicy.isCachedUrlAllowedForPreferences(
                cachedUrl = hlsUrl,
                amAnimatedArtworkEnabled = false,
                spotifyCanvasEnabled = true,
            ),
        )
    }

    @Test
    fun negativeMissCacheLruAndTtlEvictionSemantics() {
        val cache = LinkedHashMap<String, Long>(4)
        val maxEntries = 3
        val ttlMs = 1_000L

        fun record(id: String, nowMs: Long) {
            cache.remove(id)
            cache[id] = nowMs + ttlMs
            if (cache.size > maxEntries) {
                cache.entries.firstOrNull()?.key?.let { cache.remove(it) }
            }
        }

        fun isHit(id: String, nowMs: Long): Boolean {
            val exp = cache[id] ?: return false
            if (exp > nowMs) return true
            cache.remove(id)
            return false
        }

        record("v1", 100L)
        record("v2", 200L)
        record("v3", 300L)
        assertTrue(isHit("v1", 500L))

        // Adding 4th entry evicts oldest (v1).
        record("v4", 400L)
        assertFalse(isHit("v1", 500L))
        assertTrue(isHit("v2", 500L))
        assertEquals(3, cache.size)

        // Entry expires once TTL elapses.
        assertFalse(isHit("v2", 1_201L))
        assertFalse("v2" in cache)
    }
}
