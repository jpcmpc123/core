package com.maxrave.kotlinytmusicscraper.extractor

/**
 * Decides when a tier's stream URLs may be handed to the player without the synchronous `HEAD`
 * probe (`head=skip`).
 *
 * - Before any rejection, a single successful `HEAD` trusts the tier for [trustWindowMs].
 * - When the player rejects a stream that was handed over unverified ([onSkippedStreamRejected]),
 *   trust is revoked and a cooldown starts (`base`, `2×base`, … capped at [maxCooldownMs] on
 *   repeated rejections). `head=skip` only returns once **both** the cooldown elapsed **and**
 *   [requiredConsecutiveHeadOk] consecutive `HEAD` probes succeeded. Any rejected or failed `HEAD`
 *   resets that count.
 * - A video that was recently rejected never skips `HEAD` (retries must be verified), regardless
 *   of the tier-wide trust.
 *
 * One `HEAD` on track A says little about the URL of track B, hence the streak requirement.
 */
internal class HeadTrustPolicy(
    private val trustWindowMs: Long = DEFAULT_TRUST_WINDOW_MS,
    private val requiredConsecutiveHeadOk: Int = DEFAULT_REQUIRED_HEAD_OK,
    private val baseCooldownMs: Long = DEFAULT_BASE_COOLDOWN_MS,
    private val maxCooldownMs: Long = DEFAULT_MAX_COOLDOWN_MS,
    private val streakResetAfterMs: Long = DEFAULT_STREAK_RESET_MS,
    private val maxRejectedIds: Int = DEFAULT_MAX_REJECTED_IDS,
    private val nowMs: () -> Long,
) {
    private val lock = Any()
    private var trustedUntilMs = 0L
    private var cooldownUntilMs = 0L
    private var consecutiveHeadOk = 0
    private var rejectionStreak = 0
    private var lastRejectionAtMs = 0L
    private val rejectedIds = LinkedHashSet<String>()

    /** True when the `HEAD` probe may be skipped for [videoId]. */
    fun canSkipHead(videoId: String): Boolean =
        synchronized(lock) {
            nowMs() < trustedUntilMs && videoId !in rejectedIds
        }

    /** A `HEAD` probe came back reachable. */
    fun onHeadOk() {
        synchronized(lock) {
            val now = nowMs()
            consecutiveHeadOk++
            if (rejectionStreak == 0) {
                trustedUntilMs = now + trustWindowMs
            } else if (now >= cooldownUntilMs && consecutiveHeadOk >= requiredConsecutiveHeadOk) {
                trustedUntilMs = now + trustWindowMs
            }
        }
    }

    /** A `HEAD` probe was rejected (HTTP error) or failed (transport error). */
    fun onHeadFailed() {
        synchronized(lock) {
            consecutiveHeadOk = 0
            trustedUntilMs = 0L
        }
    }

    /** Records that the player rejected [videoId] regardless of how it was verified. */
    fun noteRejected(videoId: String) {
        if (videoId.isEmpty()) return
        synchronized(lock) {
            rejectedIds.remove(videoId)
            rejectedIds.add(videoId)
            while (rejectedIds.size > maxRejectedIds) {
                rejectedIds.remove(rejectedIds.first())
            }
        }
    }

    /** The player rejected a stream that was delivered with `head=skip`: revoke and cool down. */
    fun onSkippedStreamRejected(videoId: String) {
        noteRejected(videoId)
        synchronized(lock) {
            val now = nowMs()
            if (rejectionStreak > 0 && now - lastRejectionAtMs > streakResetAfterMs) {
                rejectionStreak = 0
            }
            rejectionStreak = (rejectionStreak + 1).coerceAtMost(MAX_STREAK)
            lastRejectionAtMs = now
            val cooldown = (baseCooldownMs * (1L shl (rejectionStreak - 1))).coerceAtMost(maxCooldownMs)
            cooldownUntilMs = now + cooldown
            consecutiveHeadOk = 0
            trustedUntilMs = 0L
        }
    }

    fun reset() {
        synchronized(lock) {
            trustedUntilMs = 0L
            cooldownUntilMs = 0L
            consecutiveHeadOk = 0
            rejectionStreak = 0
            lastRejectionAtMs = 0L
            rejectedIds.clear()
        }
    }

    companion object {
        const val DEFAULT_TRUST_WINDOW_MS = 5 * 60 * 1000L
        const val DEFAULT_REQUIRED_HEAD_OK = 5
        const val DEFAULT_BASE_COOLDOWN_MS = 10 * 60 * 1000L
        const val DEFAULT_MAX_COOLDOWN_MS = 30 * 60 * 1000L
        const val DEFAULT_STREAK_RESET_MS = 60 * 60 * 1000L
        const val DEFAULT_MAX_REJECTED_IDS = 32
        private const val MAX_STREAK = 8
    }
}
