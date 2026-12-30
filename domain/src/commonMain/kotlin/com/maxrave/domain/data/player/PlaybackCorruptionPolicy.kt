package com.maxrave.domain.data.player

/**
 * Pure container/cache corruption detection and single-shot recovery budget for Android playback.
 *
 * Lives in `:domain` (`commonMain`) so all classification and retry-budget rules are verified by
 * fast JVM unit tests without Android/aapt2 dependencies.
 */
object PlaybackCorruptionPolicy {
    // Media3 PlaybackException parsing error codes (3001..3004).
    const val ERROR_CODE_PARSING_CONTAINER_MALFORMED: Int = 3001
    const val ERROR_CODE_PARSING_MANIFEST_MALFORMED: Int = 3002
    const val ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED: Int = 3003
    const val ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED: Int = 3004

    private val CORRUPTION_CLASS_MARKERS =
        listOf(
            "ParserException",
            "UnrecognizedInputFormatException",
        )

    private val CORRUPTION_MESSAGE_MARKERS =
        listOf(
            "no valid varint length mask found",
            "unexpected eof",
            "invalid element",
            "invalid ebml",
            "matroska",
        )

    /**
     * Returns true when a playback exception indicates a corrupted/truncated container or cached
     * media file (e.g. `MatroskaExtractor` throwing `No valid varint length mask found` wrapped as
     * `ERROR_CODE_IO_UNSPECIFIED`), rather than a transient network/HTTP error.
     */
    fun isContainerCorruptionError(
        errorCode: Int,
        causeChainMessages: List<String>,
        causeChainClassNames: List<String> = emptyList(),
    ): Boolean {
        if (errorCode in ERROR_CODE_PARSING_CONTAINER_MALFORMED..ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED) {
            return true
        }
        if (causeChainClassNames.any { className ->
                CORRUPTION_CLASS_MARKERS.any { marker -> className.contains(marker, ignoreCase = true) }
            }
        ) {
            return true
        }
        return causeChainMessages.any { msg ->
            val lower = msg.lowercase()
            CORRUPTION_MESSAGE_MARKERS.any { marker -> lower.contains(marker) }
        }
    }
}

/**
 * Enforces a strict single-shot corruption recovery budget per track so a persistently broken
 * stream or download never loops indefinitely.
 */
class CorruptionRecoveryTracker(
    private val maxTrackedIds: Int = 64,
) {
    private val attemptedIds = LinkedHashSet<String>()

    fun canAttemptRecovery(videoId: String?): Boolean {
        if (videoId.isNullOrBlank()) return false
        return videoId !in attemptedIds
    }

    fun markAttempted(videoId: String?) {
        if (videoId.isNullOrBlank()) return
        attemptedIds.remove(videoId)
        attemptedIds.add(videoId)
        while (attemptedIds.size > maxTrackedIds) {
            val oldest = attemptedIds.firstOrNull() ?: break
            attemptedIds.remove(oldest)
        }
    }

    fun clear(videoId: String?) {
        if (videoId.isNullOrBlank()) return
        attemptedIds.remove(videoId)
    }

    fun reset() {
        attemptedIds.clear()
    }
}
