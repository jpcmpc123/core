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

    @Test
    fun headVerifiedRejectionMarksTierRejectedForThatTrackOnlyAndClearsOnConfirmOrReset() {
        var now = 10_000L
        val policy =
            ExtractorTierPolicy(
                nowMs = { now },
                trackRejectedTtlMs = 60_000L,
            )
        policy.recordServed(videoId = "1kHFyMaga7M", tier = "brave", unverified = false)
        policy.onStreamRejected("1kHFyMaga7M")

        assertTrue(policy.wasTierRejectedForTrack("brave", "1kHFyMaga7M"))
        assertFalse(policy.wasTierRejectedForTrack("brave", "OTHER_TRACK"))
        assertFalse(policy.wasTierRejectedForTrack("pipepipe.dev", "1kHFyMaga7M"))

        // Confirmed playback clears per-track rejection immediately
        policy.onPlaybackConfirmed("1kHFyMaga7M")
        assertFalse(policy.wasTierRejectedForTrack("brave", "1kHFyMaga7M"))

        // Re-reject and verify reset() (network switch/restore) clears it too
        policy.recordServed(videoId = "VL4hK-PAubQ", tier = "brave", unverified = false)
        policy.onStreamRejected("VL4hK-PAubQ")
        assertTrue(policy.wasTierRejectedForTrack("brave", "VL4hK-PAubQ"))
        policy.reset()
        assertFalse(policy.wasTierRejectedForTrack("brave", "VL4hK-PAubQ"))

        // TTL expiry clears stale entries
        policy.recordServed(videoId = "TTL_TRACK", tier = "brave", unverified = false)
        policy.onStreamRejected("TTL_TRACK")
        assertTrue(policy.wasTierRejectedForTrack("brave", "TTL_TRACK"))
        now += 60_000L
        assertFalse(policy.wasTierRejectedForTrack("brave", "TTL_TRACK"))
    }

    @Test
    fun selectProbeStreamUrlAlignsPreferredItagLanguageAndCpn() {
        val streams =
            listOf(
                140 to "https://rr1.googlevideo.com/videoplayback?itag=140&id=1",
                251 to "https://rr1.googlevideo.com/videoplayback?itag=251&id=2",
            )
        val picked251 =
            ExtractorTierPolicy.selectProbeStreamUrl(
                streams = streams,
                preferredItag = 251,
                preferredAudioLanguage = null,
                cpn = "ABC123CPN",
            )
        assertNotNull(picked251)
        assertEquals(251, picked251.first)
        assertEquals("https://rr1.googlevideo.com/videoplayback?itag=251&id=2&cpn=ABC123CPN", picked251.second)

        // Does not duplicate cpn= if already present
        val alreadyHasCpn =
            ExtractorTierPolicy.selectProbeStreamUrl(
                streams = listOf(140 to "https://rr1.googlevideo.com/videoplayback?itag=140&cpn=EXISTING"),
                preferredItag = 140,
                preferredAudioLanguage = null,
                cpn = "ABC123CPN",
            )
        assertEquals("https://rr1.googlevideo.com/videoplayback?itag=140&cpn=EXISTING", alreadyHasCpn?.second)
    }

    @Test
    fun shouldEscalateToDirectFallbackFastTracksVisionOsCooldownAndAnyBrave403() {
        var now = 10_000L
        val policy = ExtractorTierPolicy(nowMs = { now }, trackRejectedTtlMs = 60_000L)

        // 1) HEAD-skipped brave rejection (unverified = true) + logged in -> escalates immediately
        //    even if VISIONOS cooldown flag flips false between attempts
        policy.recordServed(videoId = "v_brave_skipped", tier = "brave", unverified = true)
        policy.onStreamRejected("v_brave_skipped")
        assertEquals(1, policy.rejectedTierCountForTrack("v_brave_skipped"))
        assertTrue(policy.shouldEscalateToDirectFallback("v_brave_skipped", allowTrackTierSkip = true, fastFailOnHead403 = true))
        assertTrue(policy.shouldEscalateToDirectFallback("v_brave_skipped", allowTrackTierSkip = true, fastFailOnHead403 = false))
        // Logged-out session never skips anonymous tiers
        assertFalse(policy.shouldEscalateToDirectFallback("v_brave_skipped", allowTrackTierSkip = false, fastFailOnHead403 = true))
        assertFalse(policy.shouldEscalateToDirectFallback("v_brave_skipped", allowTrackTierSkip = false, fastFailOnHead403 = false))

        // 2) Non-brave tier rejection without VISIONOS cooldown -> waits for 2nd anonymous rejection
        policy.recordServed(videoId = "v_non_brave", tier = "pipepipe.dev", unverified = false)
        policy.onStreamRejected("v_non_brave")
        assertEquals(1, policy.rejectedTierCountForTrack("v_non_brave"))
        assertFalse(policy.shouldEscalateToDirectFallback("v_non_brave", allowTrackTierSkip = true, fastFailOnHead403 = false))
        assertTrue(policy.shouldEscalateToDirectFallback("v_non_brave", allowTrackTierSkip = true, fastFailOnHead403 = true))
        policy.recordServed(videoId = "v_non_brave", tier = "local", unverified = false)
        policy.onStreamRejected("v_non_brave")
        assertEquals(2, policy.rejectedTierCountForTrack("v_non_brave"))
        assertTrue(policy.shouldEscalateToDirectFallback("v_non_brave", allowTrackTierSkip = true, fastFailOnHead403 = false))

        // 3) Post-HEAD brave 403 (unverified = false) -> escalates immediately after 1st rejection
        policy.recordServed(videoId = "v_post_head", tier = "brave", unverified = false)
        policy.onStreamRejected("v_post_head")
        assertTrue(policy.shouldEscalateToDirectFallback("v_post_head", allowTrackTierSkip = true, fastFailOnHead403 = false))
        assertFalse(policy.shouldEscalateToDirectFallback("v_post_head", allowTrackTierSkip = false, fastFailOnHead403 = false))

        // 4) Confirmation clears escalation state
        policy.onPlaybackConfirmed("v_post_head")
        assertFalse(policy.shouldEscalateToDirectFallback("v_post_head", allowTrackTierSkip = true, fastFailOnHead403 = false))

        // 5) TTL expiry clears escalation state
        now += 61_000L
        assertFalse(policy.shouldEscalateToDirectFallback("v_brave_skipped", allowTrackTierSkip = true, fastFailOnHead403 = true))
    }
}
