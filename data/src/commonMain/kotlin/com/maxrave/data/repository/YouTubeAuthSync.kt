package com.maxrave.data.repository

import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.kotlinytmusicscraper.YouTube
import com.maxrave.kotlinytmusicscraper.models.YouTubeLocale
import kotlinx.coroutines.flow.first

/**
 * Ensures [youTube] has the latest stored authentication and locale fields applied before any
 * startup request (Home, Library, Mix for you, Moods) runs, eliminating cold-start races against
 * `CommonRepositoryImpl`'s background collectors — especially for Brand Accounts whose `pageId`
 * and `authUser` would otherwise arrive after the first request already went out.
 */
internal suspend fun ensureYouTubeAuthReady(
    dataStoreManager: DataStoreManager,
    youTube: YouTube,
) {
    syncYouTubeAuthState(
        youTube = youTube,
        cookie = dataStoreManager.cookie.first(),
        pageId = dataStoreManager.pageId.first(),
        authUser = dataStoreManager.authUser.first(),
        dataSyncId = dataStoreManager.dataSyncId.first(),
        visitorData = dataStoreManager.visitorData.first(),
        location = dataStoreManager.location.first(),
        language = dataStoreManager.language.first(),
    )
}

internal fun syncYouTubeAuthState(
    youTube: YouTube,
    cookie: String,
    pageId: String,
    authUser: Int,
    dataSyncId: String,
    visitorData: String,
    location: String,
    language: String,
) {
    val targetCookie = cookie.ifEmpty { null }
    if (youTube.cookie != targetCookie) {
        youTube.cookie = targetCookie
    }
    val targetPageId = pageId.ifEmpty { null }
    if (youTube.pageId != targetPageId) {
        youTube.pageId = targetPageId
    }
    if (youTube.authUser != authUser) {
        youTube.authUser = authUser
    }
    if (youTube.dataSyncId != dataSyncId) {
        youTube.dataSyncId = dataSyncId
    }
    if (visitorData.isNotBlank() && youTube.visitorData != visitorData) {
        youTube.visitorData = visitorData
    }
    val langCode =
        try {
            language.substring(0..1)
        } catch (_: Exception) {
            "en"
        }
    val targetLocale = YouTubeLocale(location, langCode)
    if (youTube.locale != targetLocale) {
        youTube.locale = targetLocale
    }
}
