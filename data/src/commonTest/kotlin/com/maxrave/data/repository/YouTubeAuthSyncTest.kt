package com.maxrave.data.repository

import com.maxrave.kotlinytmusicscraper.YouTube
import com.maxrave.kotlinytmusicscraper.models.YouTubeLocale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class YouTubeAuthSyncTest {
    @Test
    fun `syncYouTubeAuthState applies cookie pageId authUser dataSyncId and locale for Brand Accounts`() {
        val youTube = YouTube()
        syncYouTubeAuthState(
            youTube = youTube,
            cookie = "SAPISID=abc; __Secure-3PAPISID=xyz",
            pageId = "1029384756",
            authUser = 1,
            dataSyncId = "1029384756||",
            visitorData = "CgtdemoVisitorData",
            location = "BR",
            language = "pt-BR",
        )

        assertEquals("SAPISID=abc; __Secure-3PAPISID=xyz", youTube.cookie)
        assertEquals("1029384756", youTube.pageId)
        assertEquals(1, youTube.authUser)
        assertEquals("1029384756||", youTube.dataSyncId)
        assertEquals("CgtdemoVisitorData", youTube.visitorData)
        assertEquals(YouTubeLocale("BR", "pt"), youTube.locale)
    }

    @Test
    fun `syncYouTubeAuthState clears cookie and pageId when empty without clobbering existing visitorData`() {
        val youTube = YouTube()
        youTube.visitorData = "CgtexistingVisitor"
        youTube.cookie = "SAPISID=old"
        youTube.pageId = "112233"

        syncYouTubeAuthState(
            youTube = youTube,
            cookie = "",
            pageId = "",
            authUser = 0,
            dataSyncId = "",
            visitorData = "",
            location = "US",
            language = "en",
        )

        assertNull(youTube.cookie)
        assertNull(youTube.pageId)
        assertEquals(0, youTube.authUser)
        assertEquals("", youTube.dataSyncId)
        assertEquals("CgtexistingVisitor", youTube.visitorData)
        assertEquals(YouTubeLocale("US", "en"), youTube.locale)
    }

    @Test
    fun `computeHomeAccountKey isolates Brand Accounts sharing the same cookie`() {
        val cookie = "SAPISID=shared_browser_cookie"
        val primaryKey = computeHomeAccountKey(cookie = cookie, pageId = null, authUser = 0)
        val brandKey = computeHomeAccountKey(cookie = cookie, pageId = "1029384756", authUser = 0)
        val secondAuthUserKey = computeHomeAccountKey(cookie = cookie, pageId = "1029384756", authUser = 1)

        assertEquals(computeHomeAccountKey(cookie), primaryKey)
        assertNotEquals(primaryKey, brandKey)
        assertNotEquals(brandKey, secondAuthUserKey)
        assertEquals("signed_out", computeHomeAccountKey("", pageId = "1029384756", authUser = 1))
    }

    @Test
    fun `syncYouTubeAuthState updates locale from en-US to pt-BR on language change`() {
        val youTube = YouTube()
        syncYouTubeAuthState(
            youTube = youTube,
            cookie = "SAPISID=abc",
            pageId = "",
            authUser = 0,
            dataSyncId = "",
            visitorData = "",
            location = "BR",
            language = "en-US",
        )
        assertEquals(YouTubeLocale("BR", "en"), youTube.locale)

        syncYouTubeAuthState(
            youTube = youTube,
            cookie = "SAPISID=abc",
            pageId = "",
            authUser = 0,
            dataSyncId = "",
            visitorData = "",
            location = "BR",
            language = "pt-BR",
        )
        assertEquals(YouTubeLocale("BR", "pt"), youTube.locale)
    }
}
