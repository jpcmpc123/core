package com.maxrave.data.repository

import com.maxrave.kotlinytmusicscraper.StreamResolutionException
import kotlin.test.Test
import kotlin.test.assertEquals

class StreamFailureClassificationTest {
    @Test
    fun extractorExhaustedOnlineIsTransientNotOfflineOrUnrecoverable() {
        val ex =
            StreamResolutionException(
                StreamResolutionException.Reason.EXTRACTOR_EXHAUSTED,
                "No stream URL found for 7_cLuhd7BPo",
            )
        assertEquals(StreamFailureKind.TRANSIENT_EXTRACTOR, classifyStreamFailure(ex, isOnline = true))
        assertEquals(StreamFailureKind.NO_NETWORK, classifyStreamFailure(ex, isOnline = false))
    }

    @Test
    fun noNetworkAndBotCheckPreserveClassification() {
        val noNet =
            StreamResolutionException(
                StreamResolutionException.Reason.NO_NETWORK,
                "No answer",
            )
        val botCheck =
            StreamResolutionException(
                StreamResolutionException.Reason.BOT_CHECK,
                "Sign in to confirm you're not a bot",
            )
        assertEquals(StreamFailureKind.NO_NETWORK, classifyStreamFailure(noNet, isOnline = true))
        assertEquals(StreamFailureKind.BOT_CHECK, classifyStreamFailure(botCheck, isOnline = true))
    }

    @Test
    fun refusedAndUnavailableOnlineRemainUnrecoverable() {
        val refused =
            StreamResolutionException(
                StreamResolutionException.Reason.REFUSED_BY_YOUTUBE,
                "YouTube refused abc (UNPLAYABLE)",
            )
        val unavailable =
            StreamResolutionException(
                StreamResolutionException.Reason.UNAVAILABLE,
                "No stream URL found for abc",
            )
        assertEquals(StreamFailureKind.UNRECOVERABLE, classifyStreamFailure(refused, isOnline = true))
        assertEquals(StreamFailureKind.UNRECOVERABLE, classifyStreamFailure(unavailable, isOnline = true))
        assertEquals(StreamFailureKind.NO_NETWORK, classifyStreamFailure(refused, isOnline = false))
    }
}
