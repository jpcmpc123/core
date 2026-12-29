package com.maxrave.domain.data.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnimatedArtworkPreloaderPolicyTest {
    @Test
    fun selectBestHlsRenditionPicksLowestBandwidthAtOrAbove720p() {
        val masterUrl = "https://mvod.itunes.apple.com/itunes-assets/album/master.m3u8"
        val masterPlaylist =
            """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=480x480
            480/prog_index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2600000,RESOLUTION=768x768
            768/prog_index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1080x1080
            1080/prog_index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=18000000,RESOLUTION=2048x2732
            2048/prog_index.m3u8
            """.trimIndent()

        val selected = AnimatedArtworkPreloaderPolicy.selectBestHlsRendition(masterUrl, masterPlaylist)
        assertEquals("https://mvod.itunes.apple.com/itunes-assets/album/768/prog_index.m3u8", selected)
    }

    @Test
    fun selectBestHlsRenditionReturnsNullForMediaPlaylist() {
        val mediaUrl = "https://mvod.itunes.apple.com/itunes-assets/album/768/prog_index.m3u8"
        val mediaPlaylist =
            """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:6.0,
            seg0.m4s
            #EXTINF:6.0,
            seg1.m4s
            """.trimIndent()

        assertNull(AnimatedArtworkPreloaderPolicy.selectBestHlsRendition(mediaUrl, mediaPlaylist))
        val uris = AnimatedArtworkPreloaderPolicy.extractMediaPlaylistPrefetchUris(mediaUrl, mediaPlaylist)
        assertEquals(
            listOf(
                "https://mvod.itunes.apple.com/itunes-assets/album/768/init.mp4",
                "https://mvod.itunes.apple.com/itunes-assets/album/768/seg0.m4s",
            ),
            uris,
        )
    }

    @Test
    fun cachedUrlStrictlyRespectsSourcePreferences() {
        val amHls = "https://mvod.itunes.apple.com/album/768/prog.m3u8"
        val spotifyMp4 = "https://canvaz.scdn.co/upload/artist/video/abc.mp4"

        assertTrue(AnimatedArtworkPreloaderPolicy.isCachedUrlAllowedForPreferences(amHls, amAnimatedArtworkEnabled = true, spotifyCanvasEnabled = false))
        assertFalse(AnimatedArtworkPreloaderPolicy.isCachedUrlAllowedForPreferences(amHls, amAnimatedArtworkEnabled = false, spotifyCanvasEnabled = true))

        assertTrue(AnimatedArtworkPreloaderPolicy.isCachedUrlAllowedForPreferences(spotifyMp4, amAnimatedArtworkEnabled = false, spotifyCanvasEnabled = true))
        assertFalse(AnimatedArtworkPreloaderPolicy.isCachedUrlAllowedForPreferences(spotifyMp4, amAnimatedArtworkEnabled = true, spotifyCanvasEnabled = false))

        assertFalse(AnimatedArtworkPreloaderPolicy.isCachedUrlAllowedForPreferences("", amAnimatedArtworkEnabled = true, spotifyCanvasEnabled = true))
        assertFalse(AnimatedArtworkPreloaderPolicy.isCachedUrlAllowedForPreferences(null, amAnimatedArtworkEnabled = true, spotifyCanvasEnabled = true))
    }

    @Test
    fun definitiveHttpFailureDetectionMatches403_404_410Only() {
        assertTrue(AnimatedArtworkPreloaderPolicy.isDefinitiveHttpFailure(403))
        assertTrue(AnimatedArtworkPreloaderPolicy.isDefinitiveHttpFailure(404))
        assertTrue(AnimatedArtworkPreloaderPolicy.isDefinitiveHttpFailure(410))
        assertFalse(AnimatedArtworkPreloaderPolicy.isDefinitiveHttpFailure(500))
        assertFalse(AnimatedArtworkPreloaderPolicy.isDefinitiveHttpFailure(429))
    }

    @Test
    fun revealFadeDurationIsInstantWhenReadyAndSourceLabelsMatchFormat() {
        assertEquals(0, AnimatedArtworkPreloaderPolicy.revealFadeDurationMs(wasReady = true))
        assertEquals(150, AnimatedArtworkPreloaderPolicy.revealFadeDurationMs(wasReady = false))
        assertEquals("apple_music", AnimatedArtworkPreloaderPolicy.artworkSourceLabel("https://mvod.itunes.apple.com/768/prog.m3u8"))
        assertEquals("spotify", AnimatedArtworkPreloaderPolicy.artworkSourceLabel("https://canvaz.scdn.co/upload/video/abc.mp4"))
    }
}
