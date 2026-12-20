package com.maxrave.kotlinytmusicscraper

/**
 * Why a stream resolution failed, carried out of [YouTube.player] instead of the plain
 * "No URL found" every failure used to collapse into — so the log (and any future UI)
 * can tell a refusal from an outage from a track that has no playable stream.
 */
class StreamResolutionException(
    val reason: Reason,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    enum class Reason {
        /** The player requests never got an HTTP answer (offline, captive portal, timeouts). */
        NO_NETWORK,

        /** YouTube answered but refused: a playability status other than OK, or an HTTP error status. */
        REFUSED_BY_YOUTUBE,

        /** YouTube temporarily requested an anti-bot login verification for this IP/session. */
        BOT_CHECK,

        /** The track was reached but no playable stream came out of it (gone, not started yet, empty). */
        UNAVAILABLE,

        /**
         * YouTube answered OK (device is online), but all extractors and direct fallbacks failed
         * to produce a playable URL (e.g. HTTP 403 on HEAD or transient rate limiting). Recoverable
         * via pool eviction and retry — not offline and not permanently unrecoverable.
         */
        EXTRACTOR_EXHAUSTED,
    }
}
