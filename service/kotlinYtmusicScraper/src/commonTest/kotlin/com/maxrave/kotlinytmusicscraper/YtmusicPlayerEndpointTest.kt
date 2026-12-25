package com.maxrave.kotlinytmusicscraper

import com.maxrave.kotlinytmusicscraper.models.YouTubeClient
import com.maxrave.kotlinytmusicscraper.utils.sha1
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YtmusicPlayerEndpointTest {
    @Test
    fun resolvePlayerEndpointConfigRoutesWebAndTvToWwwYouTube() {
        val webClients =
            listOf(
                YouTubeClient.WEB,
                YouTubeClient.WEB_CREATOR,
                YouTubeClient.WEB_EMBEDDED,
                YouTubeClient.TVHTML5,
                YouTubeClient.TVHTML5_SIMPLY,
                YouTubeClient.MWEB,
            )
        for (client in webClients) {
            val cfg = resolvePlayerEndpointConfig(client)
            assertEquals("https://www.youtube.com/youtubei/v1/player", cfg.url, "url for ${client.clientName}")
            assertEquals("https://www.youtube.com", cfg.origin, "origin for ${client.clientName}")
        }
    }

    @Test
    fun resolvePlayerEndpointConfigRoutesMusicToMusicYouTubeAndMobileToGoogleApis() {
        val webRemix = resolvePlayerEndpointConfig(YouTubeClient.WEB_REMIX)
        assertEquals("player", webRemix.url)
        assertEquals("https://music.youtube.com", webRemix.origin)

        val androidMusic = resolvePlayerEndpointConfig(YouTubeClient.ANDROID_MUSIC)
        assertEquals("player", androidMusic.url)
        assertEquals("https://music.youtube.com", androidMusic.origin)

        for (mobile in listOf(YouTubeClient.ANDROID, YouTubeClient.IOS, YouTubeClient.IOS_PRODUCER, YouTubeClient.VISIONOS)) {
            val cfg = resolvePlayerEndpointConfig(mobile)
            assertEquals("https://youtubei.googleapis.com/youtubei/v1/player", cfg.url, "url for ${mobile.clientName}")
            assertNull(cfg.origin, "origin should be null for ${mobile.clientName}")
        }
    }

    @Test
    fun buildSapisidAuthorizationHeaderIncludesAllAvailableSchemesWithExactOrigin() {
        val epoch = 1_766_680_000L
        val origin = "https://www.youtube.com"
        val cookies =
            mapOf(
                "SAPISID" to "sap_main",
                "__Secure-1PAPISID" to "sap_1p",
                "__Secure-3PAPISID" to "sap_3p",
            )
        val header = buildSapisidAuthorizationHeader(cookies, origin, epoch)
        val expected =
            listOf(
                "SAPISIDHASH ${epoch}_${sha1("$epoch sap_main $origin")}",
                "SAPISID1PHASH ${epoch}_${sha1("$epoch sap_1p $origin")}",
                "SAPISID3PHASH ${epoch}_${sha1("$epoch sap_3p $origin")}",
            ).joinToString(" ")
        assertEquals(expected, header)

        val musicHeader = buildSapisidAuthorizationHeader(mapOf("__Secure-3PAPISID" to "sap_3p"), "https://music.youtube.com", epoch)
        assertTrue(musicHeader!!.startsWith("SAPISID3PHASH ${epoch}_${sha1("$epoch sap_3p https://music.youtube.com")}"))

        assertNull(buildSapisidAuthorizationHeader(emptyMap(), origin, epoch))
    }
}
