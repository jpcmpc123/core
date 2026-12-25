package com.maxrave.kotlinytmusicscraper

import com.maxrave.kotlinytmusicscraper.models.YouTubeClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DirectFallbackClientsTest {
    @Test
    fun clientIdsAndReferersMatchExpectedInnerTubeProfiles() {
        assertEquals(56, YouTubeClient.WEB_EMBEDDED.xClientName)
        assertEquals("https://www.youtube.com/", YouTubeClient.WEB_EMBEDDED.referer)
        assertEquals(62, YouTubeClient.WEB_CREATOR.xClientName)
        assertEquals("https://www.youtube.com/", YouTubeClient.WEB_CREATOR.referer)
        assertEquals(7, YouTubeClient.TVHTML5.xClientName)
        assertEquals("5.20260707", YouTubeClient.TVHTML5.clientVersion)
        assertEquals("Samsung", YouTubeClient.TVHTML5.deviceMake)
        assertEquals(92, YouTubeClient.IOS_PRODUCER.xClientName)
        assertEquals(85, YouTubeClient.TVHTML5_SIMPLY.xClientName)
    }

    @Test
    fun buildDirectFallbackClientsExcludesBrokenIosAndMobileCookieClientsWhenLoggedOut() {
        val clients = buildDirectFallbackClients(altClientTried = false, hasLoginCookie = false)
        assertEquals(
            listOf(
                YouTubeClient.IOS_PRODUCER to false,
                YouTubeClient.TVHTML5 to false,
                YouTubeClient.ANDROID to false,
            ),
            clients,
        )
        assertFalse(clients.any { it.first == YouTubeClient.IOS })
        assertFalse(clients.any { it.first == YouTubeClient.ANDROID_MUSIC })
        assertFalse(clients.any { it.first == YouTubeClient.TVHTML5_SIMPLY })
    }

    @Test
    fun buildDirectFallbackClientsIncludesAuthenticatedClientsInPriorityOrderWhenLoggedIn() {
        val clients = buildDirectFallbackClients(altClientTried = false, hasLoginCookie = true)
        assertEquals(
            listOf(
                YouTubeClient.IOS_PRODUCER to false,
                YouTubeClient.TVHTML5 to true,
                YouTubeClient.WEB_CREATOR to true,
                YouTubeClient.ANDROID to false,
            ),
            clients,
        )
        assertFalse(clients.any { it.first == YouTubeClient.ANDROID && it.second })
        assertFalse(clients.any { it.first == YouTubeClient.IOS })
        assertFalse(clients.any { it.first == YouTubeClient.ANDROID_MUSIC })
        assertFalse(clients.any { it.first == YouTubeClient.TVHTML5_SIMPLY })
    }

    @Test
    fun buildDirectFallbackClientsSkipsAndroidWhenAltClientAlreadyTried() {
        val clients = buildDirectFallbackClients(altClientTried = true, hasLoginCookie = true)
        assertEquals(
            listOf(
                YouTubeClient.IOS_PRODUCER to false,
                YouTubeClient.TVHTML5 to true,
                YouTubeClient.WEB_CREATOR to true,
            ),
            clients,
        )
    }

    @Test
    fun summarizeDirectFallbackErrorCompactsMultiLineHttpJson() {
        val error =
            IllegalStateException(
                """
                Client request(POST https://music.youtube.com/youtubei/v1/player?prettyPrint=false) invalid: 400 . Text: "{
                  "error": {
                    "code": 400,
                    "message": "Request contains an invalid argument.",
                    "status": "INVALID_ARGUMENT"
                  }
                }"
                """.trimIndent(),
            )
        assertEquals("HTTP 400 INVALID_ARGUMENT", summarizeDirectFallbackError(error))
    }

    @Test
    fun summarizeDirectFallbackErrorKeepsSingleLineForGenericFailures() {
        val error = RuntimeException("Socket timeout\nwith extra stack info")
        assertEquals("Socket timeout", summarizeDirectFallbackError(error))
    }

    @Test
    fun buildDirectFallbackClientsSkipsAnonymousClientsWhenBotCheckOrLoginRequiredDetected() {
        val loggedOut =
            buildDirectFallbackClients(
                altClientTried = false,
                hasLoginCookie = false,
                skipAnonymous = true,
            )
        assertEquals(emptyList(), loggedOut)

        val loggedIn =
            buildDirectFallbackClients(
                altClientTried = false,
                hasLoginCookie = true,
                skipAnonymous = true,
            )
        assertEquals(
            listOf(
                YouTubeClient.TVHTML5 to true,
                YouTubeClient.WEB_CREATOR to true,
            ),
            loggedIn,
        )
    }
}

