package com.maxrave.kotlinytmusicscraper.extractor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ExtractTimingCancellationTest {
    @Test
    fun formatProgressJoinsCompletedAndInFlightTiers() {
        assertEquals("", ExtractTiming.formatProgress(emptyList()))
        assertEquals("brave:in_flight", ExtractTiming.formatProgress(emptyList(), activeTier = "brave"))
        assertEquals(
            "local:skipped -> pipepipe.dev:skipped",
            ExtractTiming.formatProgress(listOf("local:skipped", "pipepipe.dev:skipped")),
        )
        assertEquals(
            "brave:headHttp403=180ms/1200ms -> pipepipe.dev:in_flight",
            ExtractTiming.formatProgress(listOf("brave:headHttp403=180ms/1200ms"), activeTier = "pipepipe.dev"),
        )
    }

    @Test
    fun recordPeekAndConsumePartialProgressWithoutLeaking() {
        val videoId = "cancel_test_id_1"
        ExtractTiming.consume(videoId)

        ExtractTiming.record(videoId, "brave:in_flight")
        assertEquals("brave:in_flight", ExtractTiming.peek(videoId))

        ExtractTiming.record(videoId, "brave:headHttp403=186ms/1340ms -> pipepipe.dev:in_flight")
        assertEquals("brave:headHttp403=186ms/1340ms -> pipepipe.dev:in_flight", ExtractTiming.consume(videoId))
        assertNull(ExtractTiming.peek(videoId))
        assertNull(ExtractTiming.consume(videoId))
    }
}
