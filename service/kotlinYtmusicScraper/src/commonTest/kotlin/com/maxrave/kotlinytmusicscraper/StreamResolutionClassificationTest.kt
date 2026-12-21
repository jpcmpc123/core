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
    fun okPlayabilityWithExtractorContentRefusalIsRefusedByYouTube() {
        val refused =
            classifyNoStreamFailure(
                videoId = "refused123",
                tempRes = playerResponse(status = "OK"),
                extractorProducedStreams = false,
                botCheckDetected = false,
                isOnline = true,
                extractorContentRefusal = "Video unavailable",
            )
        assertEquals(StreamResolutionException.Reason.REFUSED_BY_YOUTUBE, refused.reason)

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
}
