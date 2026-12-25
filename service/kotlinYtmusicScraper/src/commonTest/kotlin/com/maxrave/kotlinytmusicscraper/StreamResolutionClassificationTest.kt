package com.maxrave.kotlinytmusicscraper

import com.maxrave.kotlinytmusicscraper.models.ResponseContext
import com.maxrave.kotlinytmusicscraper.models.response.PlayerResponse
import kotlin.test.Test
import kotlin.test.assertEquals

class StreamResolutionClassificationTest {
    private fun playerResponse(
        status: String,
        reason: String? = null,
    ) = PlayerResponse(
        responseContext = ResponseContext(serviceTrackingParams = emptyList()),
        playabilityStatus = PlayerResponse.PlayabilityStatus(status = status, reason = reason),
        playerConfig = null,
        streamingData = null,
        videoDetails = null,
        playbackTracking = null,
        captions = null,
    )

    @Test
    fun okPlayabilityOnlineZeroStreamsIsExtractorExhausted() {
        val ex =
            classifyNoStreamFailure(
                videoId = "7_cLuhd7BPo",
                tempRes = playerResponse(status = "OK"),
                extractorProducedStreams = false,
                botCheckDetected = false,
                isOnline = true,
            )
        assertEquals(StreamResolutionException.Reason.EXTRACTOR_EXHAUSTED, ex.reason)
    }

    @Test
    fun okPlayabilityOfflineZeroStreamsIsNoNetwork() {
        val ex =
            classifyNoStreamFailure(
                videoId = "7_cLuhd7BPo",
                tempRes = playerResponse(status = "OK"),
                extractorProducedStreams = false,
                botCheckDetected = false,
                isOnline = false,
            )
        assertEquals(StreamResolutionException.Reason.NO_NETWORK, ex.reason)
    }

    @Test
    fun okPlayabilityWithBotCheckIsBotCheck() {
        val ex =
            classifyNoStreamFailure(
                videoId = "abc123",
                tempRes = playerResponse(status = "OK"),
                extractorProducedStreams = false,
                botCheckDetected = true,
                isOnline = true,
            )
        assertEquals(StreamResolutionException.Reason.BOT_CHECK, ex.reason)
    }

    @Test
    fun okPlayabilityWithProducedStreamsIsUnavailable() {
        val ex =
            classifyNoStreamFailure(
                videoId = "abc123",
                tempRes = playerResponse(status = "OK"),
                extractorProducedStreams = true,
                botCheckDetected = false,
                isOnline = true,
            )
        assertEquals(StreamResolutionException.Reason.UNAVAILABLE, ex.reason)
    }

    @Test
    fun liveStreamOfflineIsUnavailableAndErrorIsRefused() {
        val offlineLive =
            classifyNoStreamFailure(
                videoId = "live123",
                tempRes = playerResponse(status = "LIVE_STREAM_OFFLINE", reason = "Starts in 2 hours"),
                isOnline = true,
            )
        assertEquals(StreamResolutionException.Reason.UNAVAILABLE, offlineLive.reason)

        val refused =
            classifyNoStreamFailure(
                videoId = "err123",
                tempRes = playerResponse(status = "ERROR", reason = "Video unavailable"),
                isOnline = true,
            )
        assertEquals(StreamResolutionException.Reason.REFUSED_BY_YOUTUBE, refused.reason)
    }

    @Test
    fun okPlayabilityWithGenericExtractorRefusalIsTransientAndExplicitIsRefused() {
        val genericCoppa =
            classifyNoStreamFailure(
                videoId = "kids123",
                tempRes = playerResponse(status = "OK"),
                extractorProducedStreams = false,
                botCheckDetected = false,
                isOnline = true,
                extractorContentRefusal = "This video is not available",
            )
        assertEquals(StreamResolutionException.Reason.EXTRACTOR_EXHAUSTED, genericCoppa.reason)

        val explicitPrivate =
            classifyNoStreamFailure(
                videoId = "private123",
                tempRes = playerResponse(status = "OK"),
                extractorProducedStreams = false,
                botCheckDetected = false,
                isOnline = true,
                extractorContentRefusal = "Private video",
            )
        assertEquals(StreamResolutionException.Reason.REFUSED_BY_YOUTUBE, explicitPrivate.reason)

        val webUnplayable =
            classifyNoStreamFailure(
                videoId = "dead123",
                tempRes = playerResponse(status = "UNPLAYABLE", reason = "This video is not available"),
                extractorProducedStreams = false,
                botCheckDetected = false,
                isOnline = true,
                extractorContentRefusal = "This video is not available",
            )
        assertEquals(StreamResolutionException.Reason.REFUSED_BY_YOUTUBE, webUnplayable.reason)

        val transient =
            classifyNoStreamFailure(
                videoId = "transient123",
                tempRes = playerResponse(status = "OK"),
                extractorProducedStreams = false,
                botCheckDetected = false,
                isOnline = true,
                extractorContentRefusal = null,
            )
        assertEquals(StreamResolutionException.Reason.EXTRACTOR_EXHAUSTED, transient.reason)
    }

    @Test
    fun authenticatedLoginRequiredRefusalClassifiesPrivateAndAgeWithoutFlaggingExpiredCookieOrBot() {
        val webOk = playerResponse(status = "OK")
        val privateAlt = playerResponse(status = "LOGIN_REQUIRED", reason = "This video is private")
        val ageAlt = playerResponse(status = "LOGIN_REQUIRED", reason = "This video may be inappropriate for some users.")
        val botAlt = playerResponse(status = "LOGIN_REQUIRED", reason = "Sign in to confirm you're not a bot")
        val expiredAlt = playerResponse(status = "LOGIN_REQUIRED", reason = "Please sign in")

        val selectedPrivate =
            privateAlt.takeIf {
                com.maxrave.kotlinytmusicscraper.extractor.DirectAudioFastPathState
                    .isAuthenticatedPermanentLoginRefusal(it.playabilityStatus.status, it.playabilityStatus.reason)
            } ?: webOk
        assertEquals(
            StreamResolutionException.Reason.REFUSED_BY_YOUTUBE,
            classifyNoStreamFailure("CsRO0Yqe7Ic", selectedPrivate, isOnline = true).reason,
        )

        val selectedAge =
            ageAlt.takeIf {
                com.maxrave.kotlinytmusicscraper.extractor.DirectAudioFastPathState
                    .isAuthenticatedPermanentLoginRefusal(it.playabilityStatus.status, it.playabilityStatus.reason)
            } ?: webOk
        assertEquals(
            StreamResolutionException.Reason.REFUSED_BY_YOUTUBE,
            classifyNoStreamFailure("48SdFc7R-cQ", selectedAge, isOnline = true).reason,
        )

        val selectedBot =
            botAlt.takeIf {
                com.maxrave.kotlinytmusicscraper.extractor.DirectAudioFastPathState
                    .isAuthenticatedPermanentLoginRefusal(it.playabilityStatus.status, it.playabilityStatus.reason)
            } ?: webOk
        assertEquals(
            StreamResolutionException.Reason.BOT_CHECK,
            classifyNoStreamFailure("bot123", selectedBot, botCheckDetected = true, isOnline = true).reason,
        )

        val selectedExpired =
            expiredAlt.takeIf {
                com.maxrave.kotlinytmusicscraper.extractor.DirectAudioFastPathState
                    .isAuthenticatedPermanentLoginRefusal(it.playabilityStatus.status, it.playabilityStatus.reason)
            } ?: webOk
        assertEquals(
            StreamResolutionException.Reason.EXTRACTOR_EXHAUSTED,
            classifyNoStreamFailure("expired123", selectedExpired, isOnline = true).reason,
        )
    }

    @Test
    fun webOkUploadNeverClassifiesAsRefusedWhenOptionAGuardSuppressesAltRefusal() {
        val webOk = playerResponse(status = "OK")
        val webPlayableOk = webOk.playabilityStatus.status == "OK"
        val result =
            classifyNoStreamFailure(
                videoId = "CsRO0Yqe7Ic",
                tempRes = webOk,
                extractorProducedStreams = if (webPlayableOk) false else true,
                botCheckDetected = false,
                isOnline = true,
                extractorContentRefusal = if (webPlayableOk) null else "This video is private",
            )
        assertEquals(StreamResolutionException.Reason.EXTRACTOR_EXHAUSTED, result.reason)
    }
}
