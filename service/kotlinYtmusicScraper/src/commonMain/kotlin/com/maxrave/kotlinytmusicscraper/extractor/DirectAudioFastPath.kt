package com.maxrave.kotlinytmusicscraper.extractor

import com.maxrave.common.ITAG
import com.maxrave.kotlinytmusicscraper.models.MediaType
import com.maxrave.kotlinytmusicscraper.models.ResponseContext
import com.maxrave.kotlinytmusicscraper.models.Thumbnail
import com.maxrave.kotlinytmusicscraper.models.Thumbnails
import com.maxrave.kotlinytmusicscraper.models.response.PlayerResponse
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Tracks HEAD-verification trust and failure/rejection cooldown for the direct anonymous
 * `VISIONOS 1.04` audio fast path.
 *
 * - After a direct URL passes a real HEAD check, subsequent audio resolutions skip the serial
 *   HEAD probe for [trustWindowMs] (default 5 minutes).
 * - On a single rejection (`onStreamRejected` / `recordHeadRejected`), trust is revoked immediately
 *   so the next track performs a real probe, while keeping `VISIONOS` available.
 * - On a second rejection on a **distinct** track within [rejectionStrikeWindowMs] (default
 *   5 minutes) with no intervening [markTrusted], `VISIONOS` enters a [cooldownMs] (default
 *   3 minutes) cooldown with progressive backoff (`3m → 10m → 30m`, capped at [maxCooldownMs]).
 *   A successful HEAD probe ([markTrusted]) or [clear] resets the strike and backoff.
 */
internal data class StreamRejectionOutcome(
    val ownedByVisionOs: Boolean,
    val enteredCooldown: Boolean,
)

internal class DirectAudioFastPathState(
    private val trustWindowMs: Long = DEFAULT_TRUST_WINDOW_MS,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val secondCooldownMs: Long = DEFAULT_SECOND_COOLDOWN_MS,
    private val transportCooldownMs: Long = DEFAULT_TRANSPORT_COOLDOWN_MS,
    private val maxCooldownMs: Long = DEFAULT_MAX_COOLDOWN_MS,
    private val rejectionStrikeWindowMs: Long = DEFAULT_REJECTION_STRIKE_WINDOW_MS,
    private val maxServedTracks: Int = MAX_SERVED_TRACKS,
) {
    private data class Snapshot(
        val trustedUntilMs: Long = 0L,
        val cooldownUntilMs: Long = 0L,
        val botCheckUntilMs: Long = 0L,
        val consecutiveTransportFailures: Int = 0,
        val consecutiveRejections: Int = 0,
        val pendingRejectionVideoId: String? = null,
        val pendingRejectionAtMs: Long = 0L,
        val servedVideoIds: List<String> = emptyList(),
    )

    private val state = MutableStateFlow(Snapshot())

    fun isAvailable(nowMs: Long): Boolean =
        nowMs >= state.value.cooldownUntilMs &&
            nowMs >= state.value.botCheckUntilMs

    fun isBotCheckActive(nowMs: Long): Boolean = nowMs < state.value.botCheckUntilMs

    fun markBotCheck(
        nowMs: Long,
        botCheckCooldownMs: Long = DEFAULT_BOT_CHECK_COOLDOWN_MS,
    ) {
        state.update { current ->
            current.copy(botCheckUntilMs = maxOf(current.botCheckUntilMs, nowMs + botCheckCooldownMs))
        }
    }

    fun clearBotCheck() {
        state.update { current ->
            if (current.botCheckUntilMs == 0L) current else current.copy(botCheckUntilMs = 0L)
        }
    }

    private fun Snapshot.hasActivePendingRejection(nowMs: Long): Boolean =
        pendingRejectionVideoId != null &&
            nowMs >= pendingRejectionAtMs &&
            nowMs - pendingRejectionAtMs <= rejectionStrikeWindowMs

    fun isTrusted(nowMs: Long): Boolean {
        val current = state.value
        return nowMs >= current.cooldownUntilMs &&
            nowMs < current.trustedUntilMs &&
            !current.hasActivePendingRejection(nowMs)
    }

    fun markTrusted(nowMs: Long) {
        state.update { current ->
            if (nowMs < current.cooldownUntilMs) {
                current
            } else {
                // Keep any active pending rejection strike intact until the active player
                // confirms real playback via [confirmPlayback]; a HEAD probe alone must never
                // erase the 1st strike or re-enable head=skip while a strike is pending.
                val hasPending = current.hasActivePendingRejection(nowMs)
                current.copy(
                    trustedUntilMs = if (hasPending) 0L else nowMs + trustWindowMs,
                    consecutiveTransportFailures = 0,
                )
            }
        }
    }

    /**
     * Confirms real playback on the active main player for [videoId].
     * Clears pending rejection strikes and backoff ONLY when [videoId] was actually served by
     * `VISIONOS` (never for cached/local or `BravePipe` tracks). Returns true if owned by `VISIONOS`.
     */
    fun confirmPlayback(
        videoId: String,
        nowMs: Long,
    ): Boolean {
        if (videoId.isBlank()) return false
        var ownedByVisionOs = false
        state.update { current ->
            if (videoId !in current.servedVideoIds) {
                current
            } else {
                ownedByVisionOs = true
                val nextTrustedUntil =
                    if (nowMs < current.cooldownUntilMs) {
                        current.trustedUntilMs
                    } else {
                        maxOf(current.trustedUntilMs, nowMs + trustWindowMs)
                    }
                current.copy(
                    trustedUntilMs = nextTrustedUntil,
                    consecutiveTransportFailures = 0,
                    consecutiveRejections = 0,
                    pendingRejectionVideoId = null,
                    pendingRejectionAtMs = 0L,
                    servedVideoIds = current.servedVideoIds.filterNot { it == videoId },
                )
            }
        }
        return ownedByVisionOs
    }

    fun recordServed(videoId: String) {
        if (videoId.isBlank()) return
        state.update { current ->
            val updated = current.servedVideoIds.filterNot { it == videoId } + videoId
            val trimmed =
                if (updated.size > maxServedTracks) {
                    updated.drop(updated.size - maxServedTracks)
                } else {
                    updated
                }
            current.copy(
                servedVideoIds = trimmed,
                consecutiveTransportFailures = 0,
                botCheckUntilMs = 0L,
            )
        }
    }

    private fun applyRejectionStrike(
        current: Snapshot,
        videoId: String,
        nowMs: Long,
    ): Pair<Snapshot, Boolean> {
        val windowActive =
            current.pendingRejectionVideoId != null &&
                nowMs >= current.pendingRejectionAtMs &&
                nowMs - current.pendingRejectionAtMs <= rejectionStrikeWindowMs
        val isSecondDistinctTrack =
            windowActive &&
                videoId.isNotBlank() &&
                current.pendingRejectionVideoId != videoId
        return if (isSecondDistinctTrack) {
            val rejections = (current.consecutiveRejections + 1).coerceAtMost(MAX_REJECTION_STREAK)
            current.copy(
                trustedUntilMs = 0L,
                cooldownUntilMs = nowMs + backoffCooldownMs(rejections),
                consecutiveTransportFailures = 0,
                consecutiveRejections = rejections,
                pendingRejectionVideoId = null,
                pendingRejectionAtMs = 0L,
            ) to true
        } else {
            current.copy(
                trustedUntilMs = 0L,
                consecutiveTransportFailures = 0,
                pendingRejectionVideoId = videoId.ifBlank { current.pendingRejectionVideoId },
                pendingRejectionAtMs = nowMs,
            ) to false
        }
    }

    /** Records a direct HEAD/probe rejection for [videoId]. Returns true only if global cooldown started. */
    fun recordHeadRejected(
        videoId: String,
        nowMs: Long,
    ): Boolean {
        var enteredCooldown = false
        state.update { current ->
            val (next, cooled) = applyRejectionStrike(current, videoId, nowMs)
            enteredCooldown = cooled
            next
        }
        return enteredCooldown
    }

    fun markFailedOrRejected(nowMs: Long) {
        state.update { current ->
            val rejections = (current.consecutiveRejections + 1).coerceAtMost(MAX_REJECTION_STREAK)
            current.copy(
                trustedUntilMs = 0L,
                cooldownUntilMs = nowMs + backoffCooldownMs(rejections),
                consecutiveTransportFailures = 0,
                consecutiveRejections = rejections,
                pendingRejectionVideoId = null,
                pendingRejectionAtMs = 0L,
            )
        }
    }

    /** Backoff schedule: `3m → 10m → 30m`, capped at [maxCooldownMs]. */
    internal fun backoffCooldownMs(rejections: Int): Long =
        when {
            rejections <= 1 -> cooldownMs
            rejections == 2 -> secondCooldownMs
            else -> maxCooldownMs
        }.coerceAtMost(maxCooldownMs)

    /**
     * Records a transient transport/network failure (e.g. mobile 4G timeout). Enters a short
     * [transportCooldownMs] cooldown only after [consecutiveThreshold] consecutive failures so
     * momentary mobile data congestion does not disable `VISIONOS`.
     */
    fun recordTransportFailure(
        nowMs: Long,
        consecutiveThreshold: Int = DEFAULT_TRANSPORT_FAILURE_THRESHOLD,
    ): Boolean {
        var enteredCooldown = false
        state.update { current ->
            val nextCount = current.consecutiveTransportFailures + 1
            if (nextCount >= consecutiveThreshold) {
                enteredCooldown = true
                current.copy(
                    trustedUntilMs = 0L,
                    cooldownUntilMs = nowMs + transportCooldownMs,
                    consecutiveTransportFailures = 0,
                )
            } else {
                current.copy(consecutiveTransportFailures = nextCount)
            }
        }
        return enteredCooldown
    }

    /**
     * Marks [videoId] as rejected if it was served by the direct fast path.
     * - `ownedByVisionOs`: true if `VISIONOS` served [videoId].
     * - `enteredCooldown`: true only on the 2nd distinct rejected track inside the strike window.
     */
    fun recordStreamRejected(
        videoId: String,
        nowMs: Long,
    ): StreamRejectionOutcome {
        if (videoId.isBlank()) return StreamRejectionOutcome(ownedByVisionOs = false, enteredCooldown = false)
        var outcome = StreamRejectionOutcome(ownedByVisionOs = false, enteredCooldown = false)
        state.update { current ->
            if (videoId !in current.servedVideoIds) {
                current
            } else {
                val (next, cooled) = applyRejectionStrike(current, videoId, nowMs)
                outcome = StreamRejectionOutcome(ownedByVisionOs = true, enteredCooldown = cooled)
                next.copy(servedVideoIds = current.servedVideoIds.filterNot { it == videoId })
            }
        }
        return outcome
    }

    /** Returns true if [videoId] was owned by `VISIONOS` and triggered global cooldown. */
    fun onStreamRejected(
        videoId: String,
        nowMs: Long,
    ): Boolean = recordStreamRejected(videoId, nowMs).enteredCooldown

    fun clear() {
        state.value = Snapshot()
    }

    companion object {
        const val DEFAULT_TRUST_WINDOW_MS = 5 * 60 * 1000L
        const val DEFAULT_COOLDOWN_MS = 3 * 60 * 1000L
        const val DEFAULT_SECOND_COOLDOWN_MS = 10 * 60 * 1000L
        const val DEFAULT_MAX_COOLDOWN_MS = 30 * 60 * 1000L
        const val DEFAULT_REJECTION_STRIKE_WINDOW_MS = 5 * 60 * 1000L
        private const val MAX_REJECTION_STREAK = 8
        const val DEFAULT_TRANSPORT_COOLDOWN_MS = 3 * 60 * 1000L
        const val DEFAULT_BOT_CHECK_COOLDOWN_MS = 90 * 1000L
        const val DEFAULT_TRANSPORT_FAILURE_THRESHOLD = 3
        const val MAX_SERVED_TRACKS = 32

        private val PER_TRACK_REFUSAL_STATUSES =
            setOf(
                "UNPLAYABLE",
                "LOGIN_REQUIRED",
                "CONTENT_CHECK_REQUIRED",
                "AGE_VERIFICATION_REQUIRED",
                "LIVE_STREAM_OFFLINE",
            )

        /**
         * Returns true when [status] indicates a restriction on the requested track itself rather
         * than a broken `VISIONOS` client/visitor session, so global cooldown must not be triggered.
         */
        fun isPerTrackPlayabilityRefusal(status: String?): Boolean =
            status?.uppercase() in PER_TRACK_REFUSAL_STATUSES

        /**
         * Returns true when [error] (or any cause in its chain) indicates the device has no DNS or
         * network route. Offline errors are not a YouTube `VISIONOS` refusal and must not trigger a
         * 15-minute fast-path cooldown.
         */
        fun isOfflineNetworkError(error: Throwable?): Boolean =
            com.maxrave.common.NetworkCoordinator.isOfflineNetworkError(error)

        /**
         * Returns true when [error] (or any cause in its chain) reflects a transient transport/4G
         * timeout or socket drop rather than an HTTP rejection (`403`/`404`) or broken cipher table.
         */
        fun isTransientNetworkError(error: Throwable?): Boolean =
            com.maxrave.common.NetworkCoordinator.isTransientNetworkError(error)

        private val PER_TRACK_CONTENT_EXCEPTION_CLASSES =
            setOf(
                "ContentNotAvailableException",
                "PrivateContentException",
                "AgeRestrictedContentException",
                "GeographicRestrictionException",
                "PaidContentException",
                "SoundCloudGoPlusContentException",
            )

        private val PER_TRACK_CONTENT_ERROR_PATTERNS =
            listOf(
                "this video is not available",
                "o vídeo não está disponível",
                "o video nao esta disponivel",
                "video unavailable",
                "video is unavailable",
                "private video",
                "this video is private",
                "vídeo privado",
                "has been removed",
                "no longer available",
                "não está mais disponível",
                "account associated with this video has been terminated",
                "copyright claim",
                "members-only",
                "join this channel",
                "age-restricted",
                "sign in to confirm your age",
                "cannot be watched anonymously",
                "not made this video available in your country",
                "blocked it in your country",
                "unplayable",
                "please sign in",
                "sign in to view",
                "sign in if you",
                "login_required",
                "faça login",
                "faca login",
            )

        private val DEFINITIVE_UNAVAILABLE_REASON_PATTERNS =
            listOf(
                "this video is not available",
                "video not available",
                "o vídeo não está disponível",
                "o video nao esta disponivel",
                "este vídeo não está disponível",
                "este video nao esta disponivel",
                "vídeo indisponível",
                "video indisponivel",
                "video unavailable",
                "video is unavailable",
                "private video",
                "this video is private",
                "vídeo privado",
                "has been removed",
                "this video has been removed",
                "foi removido",
                "no longer available",
                "não está mais disponível",
                "account associated with this video has been terminated",
                "copyright",
            )

        private val EXPLICIT_PRIVATE_OR_REMOVED_PATTERNS =
            listOf(
                "private video",
                "this video is private",
                "vídeo privado",
                "has been removed",
                "this video has been removed",
                "foi removido",
                "no longer available",
                "não está mais disponível",
                "account associated with this video has been terminated",
                "copyright",
            )

        private val AGE_RESTRICTED_REASON_PATTERNS =
            listOf(
                "sign in to confirm your age",
                "age-restricted",
                "cannot be watched anonymously",
                "confirm your age",
                "confirme sua idade",
                "restrição de idade",
                "restricao de idade",
                "inappropriate for some users",
            )

        private val EXTRACTOR_SIGN_IN_UNAVAILABLE_PATTERNS =
            listOf(
                "please sign in",
                "sign in to view",
                "sign in if you",
            )

        private val BOT_CHECK_REASON_PATTERNS =
            listOf(
                "bot",
                "não é um robô",
                "nao e um robo",
                "not a bot",
                "confirm you're not",
                "confirm that you're not",
                "confirm you’re not",
            )

        private val RECOVERABLE_RESTRICTION_HINTS =
            listOf(
                "login",
                "sign in",
                "fazer login",
                "age",
                "idade",
                "confirm",
                "bot",
                "country",
                "país",
                "member",
                "membro",
            )

        /**
         * Returns true when [error] (or any cause in its chain) indicates a per-track YouTube
         * content restriction or removal (unavailable, private, geo-blocked, age-gated,
         * copyright-removed), so extractor tiers are never placed into global cooldown over it.
         */
        fun isPerTrackContentError(error: Throwable?): Boolean {
            var current = error
            var depth = 0
            while (current != null && depth < 8) {
                val className = current::class.simpleName.orEmpty()
                if (className in PER_TRACK_CONTENT_EXCEPTION_CLASSES) {
                    return true
                }
                val msg = current.message?.lowercase().orEmpty()
                if (msg.isNotEmpty() && PER_TRACK_CONTENT_ERROR_PATTERNS.any { it in msg }) {
                    return true
                }
                current = current.cause
                depth++
            }
            return false
        }

        /**
         * Returns a summarized reason when [error] (or any cause in its chain) indicates a
         * definitive per-track content refusal from an extractor (unavailable, removed, private,
         * age-restricted, or sign-in required for private/restricted content), returning `null`
         * for anti-bot gates.
         */
        fun isDefinitiveExtractorUnavailable(error: Throwable?): String? {
            var current = error
            var depth = 0
            while (current != null && depth < 8) {
                val rawMsg = current.message?.trim().orEmpty()
                val msg = rawMsg.lowercase()
                if (msg.isNotEmpty()) {
                    if (BOT_CHECK_REASON_PATTERNS.any { it in msg }) {
                        return null
                    }
                    if (DEFINITIVE_UNAVAILABLE_REASON_PATTERNS.any { it in msg } ||
                        EXTRACTOR_SIGN_IN_UNAVAILABLE_PATTERNS.any { it in msg } ||
                        AGE_RESTRICTED_REASON_PATTERNS.any { it in msg }
                    ) {
                        return rawMsg.take(160)
                    }
                }
                current = current.cause
                depth++
            }
            return null
        }

        /**
         * Returns true when InnerTube [status] + [reason] reflect a temporary IP/session anti-bot
         * verification gate ("Sign in to confirm you're not a bot").
         */
        fun isBotCheck(
            status: String?,
            reason: String?,
        ): Boolean {
            if (status?.uppercase() != "LOGIN_REQUIRED") return false
            val normalized = reason?.trim()?.lowercase().orEmpty()
            if (normalized.isEmpty()) return false
            return BOT_CHECK_REASON_PATTERNS.any { it in normalized }
        }

        /**
         * Returns true when InnerTube [status] + [reason] indicate age verification gating
         * (excluding temporary anti-bot challenges).
         */
        fun isAgeRestricted(
            status: String?,
            reason: String?,
        ): Boolean {
            val normalized = reason?.trim()?.lowercase().orEmpty()
            if (normalized.isEmpty()) return false
            if (isBotCheck(status, reason)) return false
            val upper = status?.uppercase()
            if (upper != null && upper != "LOGIN_REQUIRED" && upper != "UNPLAYABLE" && upper != "ERROR") {
                return false
            }
            return AGE_RESTRICTED_REASON_PATTERNS.any { it in normalized }
        }

        /**
         * Combined age-restriction verdict across anonymous `VISIONOS` and authenticated
         * `WEB_REMIX`:
         * - true when `WEB_REMIX` itself reports age-restriction (even if `VISIONOS` is in
         *   cooldown, anonymous extractors cannot bypass authenticated age verification); or
         * - true when `VISIONOS` reports age-restriction AND `WEB_REMIX` also returns a non-bot
         *   `LOGIN_REQUIRED` response.
         */
        fun isCombinedAgeRestricted(
            visionOsReason: String?,
            visionOsMessage: String?,
            webStatus: String?,
            webReason: String?,
        ): Boolean {
            if (isAgeRestricted(webStatus, webReason)) return true
            if (visionOsReason?.lowercase() == "login_required" &&
                isAgeRestricted("LOGIN_REQUIRED", visionOsMessage) &&
                webStatus?.uppercase() == "LOGIN_REQUIRED" &&
                !isBotCheck(webStatus, webReason)
            ) {
                return true
            }
            return false
        }

        /**
         * Returns true only when InnerTube [status] + [reason] unequivocally state that the video
         * itself is deleted, private, or unavailable (not login/age/region/bot-gated).
         */
        fun isDefinitiveContentUnavailable(
            status: String?,
            reason: String?,
        ): Boolean {
            val upper = status?.uppercase()
            if (upper != "UNPLAYABLE" && upper != "ERROR") return false
            val normalized = reason?.trim()?.lowercase().orEmpty()
            if (normalized.isEmpty()) return false
            if (RECOVERABLE_RESTRICTION_HINTS.any { it in normalized }) return false
            return DEFINITIVE_UNAVAILABLE_REASON_PATTERNS.any { it in normalized }
        }

        /**
         * Returns true only when [reason] explicitly states the video is private, removed,
         * deleted, terminated, or blocked by copyright — excluding generic messages like
         * `"This video is not available"` that anonymous extractors return on COPPA /
         * Made-for-Kids tracks while authenticated `WEB_REMIX` reports `OK`.
         */
        fun isExplicitPrivateOrRemovedReason(reason: String?): Boolean {
            val normalized = reason?.trim()?.lowercase().orEmpty()
            if (normalized.isEmpty()) return false
            if (BOT_CHECK_REASON_PATTERNS.any { it in normalized }) return false
            return EXPLICIT_PRIVATE_OR_REMOVED_PATTERNS.any { it in normalized }
        }

        /**
         * Returns true only when an authenticated (`setLogin = true`) client returns
         * `LOGIN_REQUIRED` with an explicit private/removed or age-restriction reason (never on
         * generic expired-cookie prompts or anti-bot challenges).
         */
        fun isAuthenticatedPermanentLoginRefusal(
            status: String?,
            reason: String?,
        ): Boolean {
            if (status?.uppercase() != "LOGIN_REQUIRED") return false
            if (isBotCheck(status, reason)) return false
            return isExplicitPrivateOrRemovedReason(reason) || isAgeRestricted(status, reason)
        }

        /**
         * Combined verdict across anonymous `VISIONOS` and authenticated `WEB_REMIX`:
         * - true if `WEB_REMIX` itself states definitive unavailability; or
         * - true if `VISIONOS` already stated definitive unavailability AND `WEB_REMIX` returned a
         *   non-`OK`, non-`LOGIN_REQUIRED` playability status (e.g. `UNPLAYABLE`/`ERROR` with
         *   localized or empty reason).
         */
        fun isCombinedContentUnavailable(
            visionOsReason: String?,
            visionOsMessage: String?,
            webStatus: String?,
            webReason: String?,
        ): Boolean {
            if (isDefinitiveContentUnavailable(webStatus, webReason)) return true
            if (visionOsReason?.lowercase() == "unplayable" &&
                isDefinitiveContentUnavailable("UNPLAYABLE", visionOsMessage)
            ) {
                val upperWeb = webStatus?.uppercase()
                return upperWeb != null && upperWeb != "OK" && upperWeb != "LOGIN_REQUIRED"
            }
            return false
        }
    }
}

/**
 * Tracks direct fallback clients (such as `WEB_CREATOR`) that served a track, preventing retry
 * loops on the same track after a playback 403 and applying a short global cooldown to
 * `WEB_CREATOR` without ever throttling `TVHTML5` / `TVHTML5_DOWNGRADED` (COPPA/Uploads).
 */
internal class DirectFallbackClientHealth(
    private val webCreatorCooldownMs: Long = DEFAULT_WEB_CREATOR_COOLDOWN_MS,
    private val maxTrackedIds: Int = MAX_TRACKED_IDS,
) {
    private data class Snapshot(
        val servedClients: Map<String, String> = emptyMap(),
        val rejectedTrackClients: Map<String, Set<String>> = emptyMap(),
        val clientCooldownUntilMs: Map<String, Long> = emptyMap(),
    )

    private val state = MutableStateFlow(Snapshot())

    fun recordServed(
        videoId: String,
        clientName: String,
    ) {
        if (videoId.isBlank() || clientName.isBlank()) return
        state.update { current ->
            val updated = LinkedHashMap(current.servedClients)
            updated.remove(videoId)
            updated[videoId] = clientName
            while (updated.size > maxTrackedIds) {
                val eldest = updated.keys.firstOrNull() ?: break
                updated.remove(eldest)
            }
            current.copy(servedClients = updated)
        }
    }

    /**
     * Records a playback rejection for [videoId]. Returns the direct fallback client name if
     * [videoId] was served by one (so callers do not misattribute the failure to `BravePipe`).
     */
    fun recordRejected(
        videoId: String,
        nowMs: Long,
    ): String? {
        if (videoId.isBlank()) return null
        var rejectedClient: String? = null
        state.update { current ->
            val clientName = current.servedClients[videoId] ?: return@update current
            rejectedClient = clientName
            val nextServed = current.servedClients - videoId
            val nextRejectedTracks = LinkedHashMap(current.rejectedTrackClients)
            val prevSet = nextRejectedTracks.remove(videoId).orEmpty()
            nextRejectedTracks[videoId] = prevSet + clientName
            while (nextRejectedTracks.size > maxTrackedIds) {
                val eldest = nextRejectedTracks.keys.firstOrNull() ?: break
                nextRejectedTracks.remove(eldest)
            }
            val nextCooldowns =
                if (clientName == WEB_CREATOR_CLIENT_NAME) {
                    current.clientCooldownUntilMs + (clientName to maxOf(current.clientCooldownUntilMs[clientName] ?: 0L, nowMs + webCreatorCooldownMs))
                } else {
                    current.clientCooldownUntilMs
                }
            current.copy(
                servedClients = nextServed,
                rejectedTrackClients = nextRejectedTracks,
                clientCooldownUntilMs = nextCooldowns,
            )
        }
        return rejectedClient
    }

    fun isClientBlocked(
        clientName: String,
        videoId: String,
        nowMs: Long,
    ): Boolean {
        val current = state.value
        if (videoId.isNotBlank() && current.rejectedTrackClients[videoId]?.contains(clientName) == true) {
            return true
        }
        if (clientName == WEB_CREATOR_CLIENT_NAME) {
            val until = current.clientCooldownUntilMs[clientName] ?: 0L
            if (nowMs < until) return true
        }
        return false
    }

    fun confirmPlayback(videoId: String): Boolean {
        if (videoId.isBlank()) return false
        var owned = false
        state.update { current ->
            if (videoId !in current.servedClients && videoId !in current.rejectedTrackClients) {
                current
            } else {
                owned = videoId in current.servedClients
                current.copy(
                    servedClients = current.servedClients - videoId,
                    rejectedTrackClients = current.rejectedTrackClients - videoId,
                )
            }
        }
        return owned
    }

    fun clear() {
        state.value = Snapshot()
    }

    companion object {
        const val WEB_CREATOR_CLIENT_NAME = "WEB_CREATOR"
        const val DEFAULT_WEB_CREATOR_COOLDOWN_MS = 90_000L
        private const val MAX_TRACKED_IDS = 32
    }
}

/**
 * Process-wide session health registry for tracks confirmed definitively unavailable and for
 * transient YouTube anti-bot challenges.
 */
object StreamHealthRegistry {
    private const val DEFINITIVE_UNAVAILABLE_TTL_MS = 30 * 60 * 1000L
    private const val BOT_CHECK_TTL_MS = 90 * 1000L
    private const val MAX_UNAVAILABLE_ENTRIES = 64

    private data class HealthState(
        val unavailableUntilMs: Map<String, Long> = emptyMap(),
        val botCheckUntilMs: Long = 0L,
    )

    private val state = MutableStateFlow(HealthState())

    fun markDefinitiveUnavailable(
        videoId: String,
        nowMs: Long = kotlin.time.Clock.System.now().toEpochMilliseconds(),
        ttlMs: Long = DEFINITIVE_UNAVAILABLE_TTL_MS,
    ) {
        if (videoId.isBlank()) return
        val cleanId = videoId.removePrefix(com.maxrave.common.MERGING_DATA_TYPE.VIDEO)
        state.update { current ->
            val pruned = current.unavailableUntilMs.filterValues { it > nowMs }.toMutableMap()
            pruned.remove(cleanId)
            pruned[cleanId] = nowMs + ttlMs
            while (pruned.size > MAX_UNAVAILABLE_ENTRIES) {
                val eldest = pruned.keys.firstOrNull() ?: break
                pruned.remove(eldest)
            }
            current.copy(unavailableUntilMs = pruned)
        }
    }

    fun isDefinitiveUnavailable(
        videoId: String,
        nowMs: Long = kotlin.time.Clock.System.now().toEpochMilliseconds(),
    ): Boolean {
        if (videoId.isBlank()) return false
        val cleanId = videoId.removePrefix(com.maxrave.common.MERGING_DATA_TYPE.VIDEO)
        val until = state.value.unavailableUntilMs[cleanId] ?: return false
        return nowMs < until
    }

    fun clearDefinitiveUnavailable(videoId: String) {
        if (videoId.isBlank()) return
        val cleanId = videoId.removePrefix(com.maxrave.common.MERGING_DATA_TYPE.VIDEO)
        state.update { current ->
            if (cleanId !in current.unavailableUntilMs) {
                current
            } else {
                current.copy(unavailableUntilMs = current.unavailableUntilMs - cleanId)
            }
        }
    }

    fun markBotCheck(
        nowMs: Long = kotlin.time.Clock.System.now().toEpochMilliseconds(),
        ttlMs: Long = BOT_CHECK_TTL_MS,
    ) {
        state.update { current ->
            current.copy(botCheckUntilMs = maxOf(current.botCheckUntilMs, nowMs + ttlMs))
        }
    }

    fun isBotCheckActive(nowMs: Long = kotlin.time.Clock.System.now().toEpochMilliseconds()): Boolean =
        nowMs < state.value.botCheckUntilMs

    fun clearBotCheck() {
        state.update { current ->
            if (current.botCheckUntilMs == 0L) current else current.copy(botCheckUntilMs = 0L)
        }
    }

    fun clear() {
        state.value = HealthState()
    }
}

internal data class ParsedDirectVideoDetails(
    val videoId: String,
    val title: String?,
    val author: String?,
    val channelId: String,
    val lengthSeconds: String,
    val musicVideoType: String?,
    val thumbnails: List<Thumbnail>,
)

internal data class ParsedDirectPlayerResponse(
    val status: String,
    val reason: String?,
    val isLive: Boolean,
    val lengthSeconds: Int?,
    val expiresInSeconds: Int,
    val adaptiveFormats: List<PlayerResponse.StreamingData.Format>,
    val loudnessDb: Double?,
    val videoDetails: ParsedDirectVideoDetails? = null,
)

internal object DirectAudioFastPathParser {
    private val tolerantJson =
        Json {
            ignoreUnknownKeys = true
        }

    /**
     * Parses a raw InnerTube `player` response JSON defensively via [JsonObject], ignoring
     * optional/missing fields (e.g. `playerConfig`, `audioConfig`, `playbackTracking`, `captions`)
     * that would fail strict `PlayerResponse` deserialization.
     */
    fun parsePlayerJson(rawJson: String): ParsedDirectPlayerResponse? =
        runCatching {
            val root = tolerantJson.parseToJsonElement(rawJson).jsonObject
            parsePlayerJson(root)
        }.getOrNull()

    fun parsePlayerJson(root: JsonObject): ParsedDirectPlayerResponse {
        val playability = root["playabilityStatus"] as? JsonObject
        val status = playability?.stringOrNull("status") ?: "ERROR"
        val reason = playability?.stringOrNull("reason")

        val videoDetailsObj = root["videoDetails"] as? JsonObject
        val isLive = videoDetailsObj?.booleanOrNull("isLive") == true
        val lengthSeconds = videoDetailsObj?.intOrNull("lengthSeconds")
        val thumbnails =
            (videoDetailsObj?.get("thumbnail") as? JsonObject)
                ?.get("thumbnails")
                ?.let { el ->
                    (el as? kotlinx.serialization.json.JsonArray)?.mapNotNull { t ->
                        val tObj = t as? JsonObject ?: return@mapNotNull null
                        val tUrl = tObj.stringOrNull("url") ?: return@mapNotNull null
                        Thumbnail(
                            url = tUrl,
                            width = tObj.intOrNull("width"),
                            height = tObj.intOrNull("height"),
                        )
                    }
                }.orEmpty()
        val parsedVideoDetails =
            videoDetailsObj?.let { vd ->
                ParsedDirectVideoDetails(
                    videoId = vd.stringOrNull("videoId").orEmpty(),
                    title = vd.stringOrNull("title"),
                    author = vd.stringOrNull("author"),
                    channelId = vd.stringOrNull("channelId").orEmpty(),
                    lengthSeconds = lengthSeconds?.toString() ?: vd.stringOrNull("lengthSeconds").orEmpty(),
                    musicVideoType = vd.stringOrNull("musicVideoType"),
                    thumbnails = thumbnails,
                )
            }

        val audioConfig =
            (root["playerConfig"] as? JsonObject)
                ?.get("audioConfig") as? JsonObject
        val loudnessDb = audioConfig?.doubleOrNull("loudnessDb")

        val streamingData = root["streamingData"] as? JsonObject
        val expiresInSeconds = streamingData?.intOrNull("expiresInSeconds")?.takeIf { it > 0 } ?: 21_540
        val adaptiveFormats =
            streamingData
                ?.get("adaptiveFormats")
                ?.let { el -> (el as? kotlinx.serialization.json.JsonArray)?.mapNotNull(::parseFormat) }
                .orEmpty()

        return ParsedDirectPlayerResponse(
            status = status,
            reason = reason,
            isLive = isLive,
            lengthSeconds = lengthSeconds,
            expiresInSeconds = expiresInSeconds,
            adaptiveFormats = adaptiveFormats,
            loudnessDb = loudnessDb,
            videoDetails = parsedVideoDetails,
        )
    }

    private fun parseFormat(element: JsonElement): PlayerResponse.StreamingData.Format? {
        val obj = element as? JsonObject ?: return null
        val itag = obj.intOrNull("itag") ?: return null
        val url = obj.stringOrNull("url")
        val contentLength =
            obj.longOrNull("contentLength")
                ?: url?.let(::contentLengthOf)
        return PlayerResponse.StreamingData.Format(
            itag = itag,
            url = url,
            mimeType = obj.stringOrNull("mimeType") ?: "",
            bitrate = obj.intOrNull("bitrate") ?: 0,
            width = obj.intOrNull("width"),
            height = obj.intOrNull("height"),
            contentLength = contentLength,
            quality = obj.stringOrNull("quality") ?: "",
            fps = obj.intOrNull("fps"),
            qualityLabel = obj.stringOrNull("qualityLabel"),
            averageBitrate = obj.intOrNull("averageBitrate"),
            audioQuality = obj.stringOrNull("audioQuality"),
            approxDurationMs = obj.stringOrNull("approxDurationMs"),
            audioSampleRate = obj.intOrNull("audioSampleRate"),
            audioChannels = obj.intOrNull("audioChannels"),
            loudnessDb = obj.doubleOrNull("loudnessDb"),
            lastModified = obj.longOrNull("lastModified"),
            signatureCipher = obj.stringOrNull("signatureCipher") ?: obj.stringOrNull("cipher"),
            isDrc = obj.booleanOrNull("isDrc"),
        )
    }

    /**
     * Extracts playable direct audio `(itag, url)` pairs from [parsed], discarding non-playable
     * itags, live broadcasts, and URLs whose `dur=` disagrees with [expectedDurationSec].
     */
    fun extractDirectAudioStreams(
        parsed: ParsedDirectPlayerResponse,
        expectedDurationSec: Int? = null,
    ): List<Pair<Int, String>> {
        if (parsed.status != "OK" || parsed.isLive) return emptyList()
        val effectiveExpectedDur =
            expectedDurationSec?.takeIf { it > 0 }
                ?: parsed.lengthSeconds?.takeIf { it > 0 }
        return parsed.adaptiveFormats
            .asSequence()
            .filter { format ->
                format.isAudio &&
                    format.itag in ITAG.AUDIO_PLAYABLE &&
                    !format.url.isNullOrEmpty() &&
                    isUrlDurationCompatible(format.url, effectiveExpectedDur)
            }.sortedBy { format -> if (format.isDrc == true) 1 else 0 }
            .map { format -> format.itag to format.url!! }
            .toList()
    }

    /**
     * Picks the highest-priority playable audio URL for a reachability probe, aligning with the
     * player's [preferredItag] (and [ITAG.AUDIO_PROBE_ORDER] fallback) plus [preferredAudioLanguage].
     */
    fun pickHeadProbeUrl(
        streams: List<Pair<Int, String>>,
        preferredAudioLanguage: String? = null,
        preferredItag: Int? = null,
    ): String? {
        if (streams.isEmpty()) return null
        val ordered = streams.orderByAudioTrack(preferredAudioLanguage)
        if (preferredItag != null) {
            ordered.firstOrNull { it.first == preferredItag }?.second?.let { return it }
            ITAG.highQualityTwinOf(preferredItag)?.let { twin ->
                ordered.firstOrNull { it.first == twin }?.second?.let { return it }
            }
        }
        return ITAG.AUDIO_PROBE_ORDER.firstNotNullOfOrNull { target ->
            ordered.firstOrNull { it.first == target }?.second
        } ?: ordered.firstOrNull()?.second
    }

    /**
     * Merges direct audio URLs from [directResponse] (`VISIONOS`) onto [baseResponse] (typically
     * `WEB_REMIX`), preserving [baseResponse]'s `playbackTracking`, `playerConfig` (`loudnessDb`),
     * and metadata, while enforcing `dur=` compatibility against [expectedDurationSec] (falling
     * back to [baseResponse]'s or [directResponse]'s declared duration).
     *
     * Returns null if no duration-compatible playable audio stream can be produced.
     */
    fun mergeDirectAudioUrls(
        baseResponse: PlayerResponse,
        directResponse: ParsedDirectPlayerResponse,
        preferredAudioLanguage: String? = null,
        expectedDurationSec: Int? = null,
    ): PlayerResponse? {
        val effectiveExpectedDur =
            expectedDurationSec?.takeIf { it > 0 }
                ?: baseResponse.videoDetails?.lengthSeconds?.toIntOrNull()?.takeIf { it > 0 }
                ?: directResponse.lengthSeconds?.takeIf { it > 0 }
        val directStreams =
            extractDirectAudioStreams(directResponse, effectiveExpectedDur)
                .orderByAudioTrack(preferredAudioLanguage)
        if (directStreams.isEmpty()) return null

        val directPlayableAudio =
            directResponse.adaptiveFormats
                .filter { it.isAudio && it.itag in ITAG.AUDIO_PLAYABLE && !it.url.isNullOrEmpty() }
        val directFormatsByUrl = directPlayableAudio.associateBy { it.url!! }

        if (baseResponse.playabilityStatus.status != "OK" || baseResponse.streamingData == null) {
            val seenItags = HashSet<Int>()
            val filteredAdaptive =
                directStreams.mapNotNull { (itag, url) ->
                    if (!seenItags.add(itag)) return@mapNotNull null
                    val format =
                        directFormatsByUrl[url]
                            ?: directPlayableAudio.firstOrNull { it.itag == itag }
                            ?: return@mapNotNull null
                    format.copy(
                        url = url,
                        contentLength = contentLengthOf(url) ?: format.contentLength,
                    )
                }
            if (filteredAdaptive.isEmpty()) return null
            val mergedConfig =
                baseResponse.playerConfig
                    ?: com.maxrave.kotlinytmusicscraper.models.normalizeLoudnessDbToYtMusicScale(
                        com.maxrave.kotlinytmusicscraper.models.YouTubeClient.VISIONOS,
                        directResponse.loudnessDb,
                    )?.let { loudness ->
                        PlayerResponse.PlayerConfig(
                            audioConfig =
                                PlayerResponse.PlayerConfig.AudioConfig(
                                    loudnessDb = loudness,
                                    perceptualLoudnessDb = loudness,
                                ),
                        )
                    }
            return baseResponse.copy(
                playabilityStatus = baseResponse.playabilityStatus.copy(status = "OK", reason = null),
                playerConfig = mergedConfig,
                streamingData =
                    (
                        baseResponse.streamingData ?: PlayerResponse.StreamingData(
                            hlsManifestUrl = null,
                            formats = emptyList(),
                            adaptiveFormats = emptyList(),
                            expiresInSeconds = directResponse.expiresInSeconds,
                        )
                    ).copy(
                        adaptiveFormats = filteredAdaptive,
                        expiresInSeconds = directResponse.expiresInSeconds,
                    ),
            )
        }

        val matchedItags = HashSet<Int>()
        val updatedAdaptive =
            baseResponse.streamingData.adaptiveFormats.map { format ->
                val matchedUrl = directStreams.firstOrNull { it.first == format.itag }?.second
                if (matchedUrl != null && format.isAudio && format.itag in ITAG.AUDIO_PLAYABLE) {
                    matchedItags += format.itag
                    val directFormat = directFormatsByUrl[matchedUrl]
                    format.copy(
                        url = matchedUrl,
                        contentLength = contentLengthOf(matchedUrl) ?: directFormat?.contentLength ?: format.contentLength,
                        bitrate = directFormat?.bitrate ?: format.bitrate,
                        audioSampleRate = directFormat?.audioSampleRate ?: format.audioSampleRate,
                        isDrc = directFormat?.isDrc ?: format.isDrc,
                    )
                } else {
                    format
                }
            }.toMutableList()

        // Append any playable audio format carried by VISIONOS that WEB_REMIX omitted.
        for ((itag, url) in directStreams) {
            if (itag !in matchedItags) {
                val directFormat =
                    directFormatsByUrl[url]
                        ?: directPlayableAudio.firstOrNull { it.itag == itag }
                        ?: continue
                matchedItags += itag
                updatedAdaptive +=
                    directFormat.copy(
                        url = url,
                        contentLength = contentLengthOf(url) ?: directFormat.contentLength,
                    )
            }
        }

        val hasPlayableAudio =
            updatedAdaptive.any { it.isAudio && it.itag in ITAG.AUDIO_PLAYABLE && !it.url.isNullOrEmpty() }
        if (!hasPlayableAudio) return null

        val expiresIn =
            directResponse.expiresInSeconds.takeIf { it > 0 }
                ?: baseResponse.streamingData.expiresInSeconds
        return baseResponse.copy(
            streamingData =
                baseResponse.streamingData.copy(
                    adaptiveFormats = updatedAdaptive,
                    expiresInSeconds = expiresIn,
                ),
        )
    }

    /**
     * Builds a complete standalone [PlayerResponse] from [directResponse] (`VISIONOS`) so playback
     * can begin immediately without waiting for `WEB_REMIX` (`playbackTracking` / `captions`).
     *
     * Validates `dur=` against [expectedDurationSec] (when available) or [directResponse]'s own
     * declared duration, and populates `playerConfig.audioConfig.loudnessDb` and `videoDetails`.
     */
    fun buildStandalonePlayerResponse(
        videoId: String,
        directResponse: ParsedDirectPlayerResponse,
        preferredAudioLanguage: String? = null,
        expectedDurationSec: Int? = null,
    ): PlayerResponse? {
        if (directResponse.status != "OK" || directResponse.isLive) return null
        val vd = directResponse.videoDetails
        val effectiveExpectedDur =
            expectedDurationSec?.takeIf { it > 0 }
                ?: directResponse.lengthSeconds?.takeIf { it > 0 }
        val directStreams =
            extractDirectAudioStreams(directResponse, effectiveExpectedDur)
                .orderByAudioTrack(preferredAudioLanguage)
        if (directStreams.isEmpty()) return null

        val directPlayableAudio =
            directResponse.adaptiveFormats
                .filter { it.isAudio && it.itag in ITAG.AUDIO_PLAYABLE && !it.url.isNullOrEmpty() }
        val directFormatsByUrl = directPlayableAudio.associateBy { it.url!! }

        val adaptiveFormats =
            directStreams.mapNotNull { (itag, url) ->
                val format =
                    directFormatsByUrl[url]
                        ?: directPlayableAudio.firstOrNull { it.itag == itag }
                        ?: return@mapNotNull null
                format.copy(
                    url = url,
                    contentLength = contentLengthOf(url) ?: format.contentLength,
                )
            }
        if (adaptiveFormats.isEmpty()) return null

        val resolvedLengthStr =
            vd?.lengthSeconds?.takeIf { it.isNotBlank() }
                ?: effectiveExpectedDur?.toString()
                ?: return null

        val playerConfig =
            com.maxrave.kotlinytmusicscraper.models.normalizeLoudnessDbToYtMusicScale(
                com.maxrave.kotlinytmusicscraper.models.YouTubeClient.VISIONOS,
                directResponse.loudnessDb,
            )?.let { loudness ->
                PlayerResponse.PlayerConfig(
                    audioConfig =
                        PlayerResponse.PlayerConfig.AudioConfig(
                            loudnessDb = loudness,
                            perceptualLoudnessDb = loudness,
                        ),
                )
            }
        val videoDetails =
            PlayerResponse.VideoDetails(
                videoId = vd?.videoId?.takeIf { it.isNotBlank() } ?: videoId,
                title = vd?.title,
                author = vd?.author,
                channelId = vd?.channelId.orEmpty(),
                authorAvatar = null,
                authorSubCount = null,
                lengthSeconds = resolvedLengthStr,
                isLive = false,
                musicVideoType = vd?.musicVideoType,
                viewCount = null,
                thumbnail = Thumbnails(vd?.thumbnails.orEmpty()),
                description = null,
            )
        return PlayerResponse(
            responseContext = ResponseContext(serviceTrackingParams = emptyList()),
            playabilityStatus = PlayerResponse.PlayabilityStatus(status = "OK", reason = null),
            playerConfig = playerConfig,
            streamingData =
                PlayerResponse.StreamingData(
                    hlsManifestUrl = null,
                    formats = emptyList(),
                    adaptiveFormats = adaptiveFormats,
                    expiresInSeconds = directResponse.expiresInSeconds,
                ),
            videoDetails = videoDetails,
            playbackTracking = null,
            captions = null,
        )
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull

    private fun JsonObject.intOrNull(key: String): Int? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.let { prim ->
            prim.intOrNull ?: prim.contentOrNull?.toIntOrNull()
        }

    private fun JsonObject.longOrNull(key: String): Long? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.let { prim ->
            prim.longOrNull ?: prim.contentOrNull?.toLongOrNull()
        }

    private fun JsonObject.doubleOrNull(key: String): Double? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.let { prim ->
            prim.doubleOrNull ?: prim.contentOrNull?.toDoubleOrNull()
        }

    private fun JsonObject.booleanOrNull(key: String): Boolean? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull
}

/**
 * Classifies whether a resolved track is a [MediaType.Song] or [MediaType.Video].
 *
 * When [isDirectFastPath] is true (immediate `VISIONOS` return without waiting for `WEB_REMIX`),
 * thumbnails frequently arrive in 4:3 (`480x360` / `120x90`) even for official songs because
 * `VISIONOS` targets the main YouTube client rather than YouTube Music. In that mode we treat the
 * track as [MediaType.Song] unless [knownMusicVideoType] or [PlayerResponse.VideoDetails.musicVideoType]
 * explicitly identifies it as `MUSIC_VIDEO_TYPE_OMV` or `MUSIC_VIDEO_TYPE_UGC`.
 */
internal fun classifyMediaType(
    videoDetails: PlayerResponse.VideoDetails?,
    isDirectFastPath: Boolean,
    knownMusicVideoType: String? = null,
): MediaType {
    val effectiveType =
        videoDetails?.musicVideoType?.takeIf { it.isNotBlank() }
            ?: knownMusicVideoType?.takeIf { it.isNotBlank() }
    if (effectiveType == "MUSIC_VIDEO_TYPE_ATV") return MediaType.Song
    val thumbs = videoDetails?.thumbnail?.thumbnails.orEmpty()
    if (!isDirectFastPath) {
        val firstThumb = thumbs.firstOrNull()
        return if (firstThumb?.height == firstThumb?.width && firstThumb != null) MediaType.Song else MediaType.Video
    }
    if (thumbs.any { it.width != null && it.width > 0 && it.width == it.height }) {
        return MediaType.Song
    }
    if (videoDetails?.author?.endsWith(" - Topic", ignoreCase = true) == true) {
        return MediaType.Song
    }
    if (effectiveType == "MUSIC_VIDEO_TYPE_OMV" || effectiveType == "MUSIC_VIDEO_TYPE_UGC") {
        return MediaType.Video
    }
    return if (videoDetails != null) MediaType.Song else MediaType.Video
}
