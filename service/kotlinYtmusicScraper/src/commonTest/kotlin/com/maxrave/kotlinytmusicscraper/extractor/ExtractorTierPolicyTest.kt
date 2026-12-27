package com.maxrave.kotlinytmusicscraper.extractor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExtractorTierPolicyTest {
    @Test
    fun headVerifiedStreamRejectedWith403ResetsTrustStreak() {
        var now = 1_000L
        val policy =
            ExtractorTierPolicy(
                nowMs = { now },
                requiredConsecutiveHeadOk = 3,
                trustWindowMs = 60_000L,
            )

        // Earn HEAD skip trust for "local" tier
        repeat(3) { policy.onHeadOk("local") }
        assertTrue(policy.canSkipHead("local", "vid1"))

        // Serve a HEAD-verified (unverified = false) stream
        policy.recordServed(videoId = "vid1", tier = "local", unverified = false)

        // Player rejects it with HTTP 403
        val outcome = policy.onStreamRejected("vid1")
        assertNull(outcome.unverifiedTier)
        assertEquals("local", outcome.servedTier)

        // Trust streak must be reset so subsequent extracts probe HEAD again
        assertFalse(policy.canSkipHead("local", "vid2"))
    }

    @Test
    fun skippedTierProbeIsThrottledToAtLeast60Seconds() {
        var now = 10_000L
        val policy = ExtractorTierPolicy(nowMs = { now })

        assertTrue(policy.canProbeSkippedTier("pipepipe.dev"))
        now += 30_000L
        assertFalse(policy.canProbeSkippedTier("pipepipe.dev"))
        now += 29_999L
        assertFalse(policy.canProbeSkippedTier("pipepipe.dev"))
        now += 1L
        assertTrue(policy.canProbeSkippedTier("pipepipe.dev"))
    }

    @Test
    fun shouldMarkTierBrokenExcludesPerTrackContentAndTransientErrors() {
        assertFalse(
            ExtractorTierPolicy.shouldMarkTierBroken(
                error = RuntimeException("Please sign in to view this video"),
            ),
        )
        assertFalse(
            ExtractorTierPolicy.shouldMarkTierBroken(
                error = RuntimeException("Obfuscated"),
                isTypedContentUnavailable = true,
            ),
        )
        assertFalse(
            ExtractorTierPolicy.shouldMarkTierBroken(
                error = java.net.SocketTimeoutException("timeout"),
            ),
        )
        assertTrue(
            ExtractorTierPolicy.shouldMarkTierBroken(
                error = RuntimeException("Cipher extraction failed due to player JS change"),
            ),
        )
    }

    @Test
    fun signInPatternsClassifyAsPerTrackAndBotCheckIsExcludedFromDefinitiveUnavailable() {
        assertTrue(DirectAudioFastPathState.isPerTrackContentError(RuntimeException("Please sign in")))
        assertTrue(DirectAudioFastPathState.isPerTrackContentError(RuntimeException("Sign in to view this video")))
        assertTrue(DirectAudioFastPathState.isPerTrackContentError(RuntimeException("LOGIN_REQUIRED")))
        assertTrue(DirectAudioFastPathState.isPerTrackContentError(RuntimeException("Faça login para assistir")))

        assertNotNull(DirectAudioFastPathState.isDefinitiveExtractorUnavailable(RuntimeException("Video unavailable")))
        assertNotNull(DirectAudioFastPathState.isDefinitiveExtractorUnavailable(RuntimeException("Sign in to view this video")))
        assertNull(
            DirectAudioFastPathState.isDefinitiveExtractorUnavailable(
                RuntimeException("Sign in to confirm you're not a bot"),
            ),
        )
    }

    @Test
    fun extractRefusalSupportsRecordPeekConsumeAndLruBound() {
        for (i in 0 until 40) {
            ExtractRefusal.record("ref_$i", "reason_$i")
        }
        // Oldest entries beyond MAX_ENTRIES (32) are evicted
        assertNull(ExtractRefusal.peek("ref_0"))
        assertEquals("reason_39", ExtractRefusal.peek("ref_39"))
        assertEquals("reason_39", ExtractRefusal.consume("ref_39"))
        assertNull(ExtractRefusal.peek("ref_39"))
    }

    @Test
    fun head403ShortCircuitsAndSkipsTierPunishmentForPerTrackRejections() {
        // Prior stream rejection (e.g. VISIONOS already rejected this track): 1st Brave 403 short-circuits
        assertTrue(ExtractorTierPolicy.shouldShortCircuitHead403(priorStreamRejected = true, head403Count = 1))
        assertFalse(ExtractorTierPolicy.shouldMarkTierBrokenAfterHead403(priorStreamRejected = true, head403Count = 1))

        // First-time track: 1st 403 tries fallback and may flag an isolated tier; 2nd 403 short-circuits without breaking PipePipe/Faraday
        assertFalse(ExtractorTierPolicy.shouldShortCircuitHead403(priorStreamRejected = false, head403Count = 1))
        assertTrue(ExtractorTierPolicy.shouldMarkTierBrokenAfterHead403(priorStreamRejected = false, head403Count = 1))
        assertTrue(ExtractorTierPolicy.shouldShortCircuitHead403(priorStreamRejected = false, head403Count = 2))
        assertFalse(ExtractorTierPolicy.shouldMarkTierBrokenAfterHead403(priorStreamRejected = false, head403Count = 2))
    }

    @Test
    fun canSkipHeadReturnsFalseWhenPriorStreamRejectedEvenIfTierTrusted() {
        var now = 1_000L
        val policy = ExtractorTierPolicy(nowMs = { now })
        policy.onHeadOk("brave")
        assertTrue(policy.canSkipHead("brave", "0CS5G7lhg8c", priorStreamRejected = false))
        assertFalse(policy.canSkipHead("brave", "0CS5G7lhg8c", priorStreamRejected = true))
    }

    @Test
    fun fastFailOnHead403ShortCircuitsFirst403WithoutMarkingTierBroken() {
        assertTrue(
            ExtractorTierPolicy.shouldShortCircuitHead403(
                priorStreamRejected = false,
                head403Count = 1,
                fastFailOnHead403 = true,
            ),
        )
        assertFalse(
            ExtractorTierPolicy.shouldMarkTierBrokenAfterHead403(
                priorStreamRejected = false,
                head403Count = 1,
                fastFailOnHead403 = true,
            ),
        )
    }
}
