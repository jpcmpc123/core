package com.maxrave.kotlinytmusicscraper

import com.maxrave.kotlinytmusicscraper.models.YouTubeClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DirectFallbackClientsTest {
    @Test
    fun buildDirectFallbackClientsExcludesBrokenIosAndMobileCookieClientsWhenLoggedOut() {
        val clients = buildDirectFallbackClients(altClientTried = false, hasLoginCookie = false)
        assertEquals(
            listOf(
                YouTubeClient.ANDROID to false,
            ),
            clients,
        )
        assertFalse(clients.any { it.first == YouTubeClient.IOS })
        assertFalse(clients.any { it.first == YouTubeClient.ANDROID_MUSIC })
        assertFalse(clients.any { it.first == YouTubeClient.TVHTML5_SIMPLY })
    }

    @Test
    fun buildDirectFallbackClientsIncludesAuthenticatedTvHtml5OnlyWhenLoggedIn() {
        val clients = buildDirectFallbackClients(altClientTried = false, hasLoginCookie = true)
        assertEquals(
            listOf(
                YouTubeClient.ANDROID to false,
                YouTubeClient.TVHTML5 to true,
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
                YouTubeClient.TVHTML5 to true,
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
    fun buildDirectFallbackClientsSkipsAnonymousAndroidWhenBotCheckDetected() {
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
        assertEquals(listOf(YouTubeClient.TVHTML5 to true), loggedIn)
    }
}

