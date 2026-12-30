package com.maxrave.kotlinytmusicscraper.extractor

/**
 * Shared, platform-independent policy governing extractor tier health, per-tier [HeadTrustPolicy],
 * last-served tier attribution (including HEAD-verified tracks that later return HTTP 403), and
 * spaced cooldown probing so batch downloads never hammer broken tiers or trip global cooldowns on
 * per-track content errors.
 */
internal class ExtractorTierPolicy(
    private val nowMs: () -> Long,
    private val skippedTierProbeIntervalMs: Long = DEFAULT_SKIPPED_TIER_PROBE_INTERVAL_MS,
    private val maxTrackedIds: Int = DEFAULT_MAX_TRACKED_IDS,
    private val trustWindowMs: Long = HeadTrustPolicy.DEFAULT_TRUST_WINDOW_MS,
    private val requiredConsecutiveHeadOk: Int = HeadTrustPolicy.DEFAULT_REQUIRED_HEAD_OK,
    private val baseCooldownMs: Long = HeadTrustPolicy.DEFAULT_BASE_COOLDOWN_MS,
    private val maxCooldownMs: Long = HeadTrustPolicy.DEFAULT_MAX_COOLDOWN_MS,
    private val trackRejectedTtlMs: Long = DEFAULT_TRACK_REJECTED_TTL_MS,
) {
    private val lock = Any()
    private val policies = HashMap<String, HeadTrustPolicy>()
    private val unverifiedExtracts = LinkedHashMap<String, String>()
    private val lastServedTiers = LinkedHashMap<String, String>()
    private val lastSkippedProbeAtMs = HashMap<String, Long>()
    private val trackRejectedTiers = LinkedHashMap<String, MutableMap<String, Long>>()
    private val trackPostHeadBraveRejected = LinkedHashMap<String, Long>()

    private fun policyFor(tier: String): HeadTrustPolicy =
        synchronized(lock) {
            policies.getOrPut(tier) {
                HeadTrustPolicy(
                    trustWindowMs = trustWindowMs,
                    requiredConsecutiveHeadOk = requiredConsecutiveHeadOk,
                    baseCooldownMs = baseCooldownMs,
                    maxCooldownMs = maxCooldownMs,
                    nowMs = nowMs,
                )
            }
        }

    fun canSkipHead(
        tier: String,
        videoId: String,
        priorStreamRejected: Boolean = false,
    ): Boolean = !priorStreamRejected && policyFor(tier).canSkipHead(videoId)

    fun onHeadOk(tier: String) {
        policyFor(tier).onHeadOk()
    }

    fun onHeadFailed(tier: String) {
        policyFor(tier).onHeadFailed()
    }

    fun recordServed(
        videoId: String,
        tier: String,
        unverified: Boolean,
    ) {
        if (videoId.isEmpty()) return
        synchronized(lock) {
            lastServedTiers.remove(videoId)
            lastServedTiers[videoId] = tier
            while (lastServedTiers.size > maxTrackedIds) {
                lastServedTiers.remove(lastServedTiers.keys.firstOrNull() ?: break)
            }
            unverifiedExtracts.remove(videoId)
            if (unverified) {
                unverifiedExtracts[videoId] = tier
                while (unverifiedExtracts.size > maxTrackedIds) {
                    unverifiedExtracts.remove(unverifiedExtracts.keys.firstOrNull() ?: break)
                }
            }
        }
    }

    fun clearUnverified(videoId: String) {
        if (videoId.isEmpty()) return
        synchronized(lock) {
            unverifiedExtracts.remove(videoId)
        }
    }

    /**
     * Outcome of handling a player/downloader rejection for [videoId].
     * - [unverifiedTier]: non-null when the rejected stream had bypassed `HEAD` (`head=skip`).
     * - [servedTier]: last tier that delivered [videoId], even if it had passed a `HEAD` probe.
     */
    data class RejectionOutcome(
        val unverifiedTier: String?,
        val servedTier: String?,
    )

    fun onStreamRejected(
        videoId: String,
        fallbackTier: String = "brave",
    ): RejectionOutcome {
        val now = nowMs()
        val (unverifiedTier, servedTier) =
            synchronized(lock) {
                val uv = unverifiedExtracts.remove(videoId)
                val served = lastServedTiers.remove(videoId)
                val rejectedForTrack = uv ?: served
                if (videoId.isNotEmpty() && rejectedForTrack != null) {
                    val tiers = trackRejectedTiers.remove(videoId) ?: HashMap()
                    tiers[rejectedForTrack] = now + trackRejectedTtlMs
                    trackRejectedTiers[videoId] = tiers
                    while (trackRejectedTiers.size > maxTrackedIds) {
                        trackRejectedTiers.remove(trackRejectedTiers.keys.firstOrNull() ?: break)
                    }
                    if (rejectedForTrack == "brave") {
                        trackPostHeadBraveRejected.remove(videoId)
                        trackPostHeadBraveRejected[videoId] = now + trackRejectedTtlMs
                        while (trackPostHeadBraveRejected.size > maxTrackedIds) {
                            trackPostHeadBraveRejected.remove(trackPostHeadBraveRejected.keys.firstOrNull() ?: break)
                        }
                    }
                }
                uv to served
            }
        if (unverifiedTier != null) {
            policyFor(unverifiedTier).onSkippedStreamRejected(videoId)
        } else if (servedTier != null) {
            val policy = policyFor(servedTier)
            policy.noteRejected(videoId)
            policy.onHeadFailed()
        } else {
            policyFor(fallbackTier).noteRejected(videoId)
        }
        return RejectionOutcome(unverifiedTier = unverifiedTier, servedTier = servedTier)
    }

    fun wasTierRejectedForTrack(
        tier: String,
        videoId: String,
    ): Boolean {
        if (videoId.isEmpty()) return false
        val now = nowMs()
        return synchronized(lock) {
            val tiers = trackRejectedTiers[videoId] ?: return false
            val expiry = tiers[tier] ?: return false
            if (now >= expiry) {
                tiers.remove(tier)
                if (tiers.isEmpty()) trackRejectedTiers.remove(videoId)
                false
            } else {
                true
            }
        }
    }

    fun rejectedTierCountForTrack(videoId: String): Int {
        if (videoId.isEmpty()) return 0
        val now = nowMs()
        return synchronized(lock) {
            val tiers = trackRejectedTiers[videoId] ?: return 0
            tiers.entries.removeAll { (_, expiry) -> now >= expiry }
            if (tiers.isEmpty()) {
                trackRejectedTiers.remove(videoId)
                0
            } else {
                tiers.size
            }
        }
    }

    private fun wasBraveRejectedLocked(
        videoId: String,
        now: Long,
    ): Boolean {
        val expiry = trackPostHeadBraveRejected[videoId] ?: return false
        if (now >= expiry) {
            trackPostHeadBraveRejected.remove(videoId)
            return false
        }
        return true
    }

    /**
     * Decide whether anonymous extractor tiers should be short-circuited in favor of direct
     * authenticated InnerTube fallback (`IOS_PRODUCER` / `TVHTML5` / `WEB_CREATOR`).
     *
     * - Logged-out sessions (`allowTrackTierSkip == false`) never skip anonymous tiers.
     * - When `VISIONOS` is in cooldown (`fastFailOnHead403 == true`) or `brave` already failed
     *   with HTTP 403 (whether `HEAD-verified` or `HEAD-skipped`), escalate after just **1**
     *   anonymous rejection.
     * - Otherwise escalate after **2** anonymous rejections so `Max retries (2)` is never exhausted
     *   before reaching `IOS_PRODUCER`.
     */
    fun shouldEscalateToDirectFallback(
        videoId: String,
        allowTrackTierSkip: Boolean,
        fastFailOnHead403: Boolean = false,
    ): Boolean {
        if (!allowTrackTierSkip || videoId.isEmpty()) return false
        val now = nowMs()
        return synchronized(lock) {
            val tiers = trackRejectedTiers[videoId] ?: return false
            tiers.entries.removeAll { (_, expiry) -> now >= expiry }
            if (tiers.isEmpty()) {
                trackRejectedTiers.remove(videoId)
                return false
            }
            val threshold = if (fastFailOnHead403 || wasBraveRejectedLocked(videoId, now)) 1 else 2
            tiers.size >= threshold
        }
    }

    fun onPlaybackConfirmed(videoId: String) {
        if (videoId.isEmpty()) return
        synchronized(lock) {
            trackRejectedTiers.remove(videoId)
            trackPostHeadBraveRejected.remove(videoId)
        }
    }

    /**
     * Returns true at most once per [skippedTierProbeIntervalMs] for a tier that is currently in
     * cooldown, preventing repeated re-execution of skipped tiers across bursts of tracks.
     */
    fun canProbeSkippedTier(tier: String): Boolean {
        val now = nowMs()
        return synchronized(lock) {
            val last = lastSkippedProbeAtMs[tier]
            if (last != null && now >= last && now - last < skippedTierProbeIntervalMs) {
                false
            } else {
                lastSkippedProbeAtMs[tier] = now
                true
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            policies.values.forEach { it.reset() }
            unverifiedExtracts.clear()
            lastServedTiers.clear()
            lastSkippedProbeAtMs.clear()
            trackRejectedTiers.clear()
            trackPostHeadBraveRejected.clear()
        }
    }

    companion object {
        const val DEFAULT_SKIPPED_TIER_PROBE_INTERVAL_MS = 60_000L
        const val DEFAULT_MAX_TRACKED_IDS = 32
        const val DEFAULT_TRACK_REJECTED_TTL_MS = 5 * 60 * 1000L

        /**
         * Selects the exact candidate URL that playback will prefer (matching `orderByAudioTrack` +
         * `preferredItag` / twin / `ITAG.AUDIO_PROBE_ORDER`) and appends `&cpn=` identically to
         * `StreamRepositoryImpl` so the extractor's `GET Range: bytes=0-1023` probe matches ExoPlayer.
         */
        fun selectProbeStreamUrl(
            streams: List<Pair<Int, String>>,
            preferredItag: Int? = null,
            preferredAudioLanguage: String? = null,
            cpn: String? = null,
        ): Pair<Int, String>? {
            if (streams.isEmpty()) return null
            val ordered = streams.orderByAudioTrack(preferredAudioLanguage)
            val chosen =
                preferredItag?.let { target ->
                    ordered.firstOrNull { it.first == target }
                        ?: com.maxrave.common.ITAG.highQualityTwinOf(target)?.let { twin ->
                            ordered.firstOrNull { it.first == twin }
                        }
                }
                    ?: com.maxrave.common.ITAG.AUDIO_PROBE_ORDER.firstNotNullOfOrNull { target ->
                        ordered.firstOrNull { it.first == target }
                    }
                    ?: ordered.firstOrNull { it.first in com.maxrave.common.ITAG.AUDIO_PLAYABLE }
                    ?: ordered.firstOrNull { it.first in com.maxrave.common.ITAG.VIDEO }
                    ?: return null
            val rawUrl = chosen.second
            val effectiveUrl =
                if (!cpn.isNullOrBlank() && !rawUrl.contains("cpn=")) {
                    "$rawUrl&cpn=$cpn"
                } else {
                    rawUrl
                }
            return chosen.first to effectiveUrl
        }

        /**
         * Returns true only when an extractor failure represents a tier-level breakage rather than
         * a transient network drop or a per-track content restriction (including sign-in/private
         * or unavailable videos).
         */
        fun shouldMarkTierBroken(
            error: Throwable,
            isTypedContentUnavailable: Boolean = false,
        ): Boolean =
            !isTypedContentUnavailable &&
                !DirectAudioFastPathState.isTransientNetworkError(error) &&
                !DirectAudioFastPathState.isPerTrackContentError(error)

        /**
         * Returns true when extractor fallback tiers should abort early after HTTP 403 HEAD
         * rejections and hand control back to direct InnerTube fallback (`WEB_REMIX`/`IOS_PRODUCER`).
         * [fastFailOnHead403] is set when `VISIONOS` is already in cooldown and an authenticated
         * direct fallback is available, cutting wasted `pipepipe.dev` round-trips.
         */
        fun shouldShortCircuitHead403(
            priorStreamRejected: Boolean,
            head403Count: Int,
            fastFailOnHead403: Boolean = false,
        ): Boolean = ((priorStreamRejected || fastFailOnHead403) && head403Count >= 1) || head403Count >= 2

        /**
         * Returns true only when an HTTP 403 HEAD rejection looks isolated to one extractor tier
         * rather than a per-track/session restriction already seen by `VISIONOS` or another tier.
         */
        fun shouldMarkTierBrokenAfterHead403(
            priorStreamRejected: Boolean,
            head403Count: Int,
            fastFailOnHead403: Boolean = false,
        ): Boolean = !priorStreamRejected && !fastFailOnHead403 && head403Count <= 1
    }
}
