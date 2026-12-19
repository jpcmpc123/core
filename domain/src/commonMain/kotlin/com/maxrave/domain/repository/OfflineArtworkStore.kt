package com.maxrave.domain.repository

/**
 * Persistent artwork store backing downloaded and fully-cached tracks so covers remain available
 * offline even when Coil's LRU thumbnail cache (`cacheDir/image_cache`) is evicted or cleared.
 *
 * Only Android provides an implementation today; JVM/Desktop/iOS resolve this as absent (`null`).
 */
interface OfflineArtworkStore {
    /**
     * O(1) non-blocking lookup returning the absolute path of the stored artwork file for [url],
     * or `null` when not persisted. Never performs blocking disk I/O after initial index load.
     */
    fun findFilePath(url: String): String?

    /**
     * Downloads (at [OfflineArtworkKey.OFFLINE_ARTWORK_TARGET_PX]) and atomically persists the
     * artwork for [url] if absent. Returns `true` if the artwork is stored after the call.
     */
    suspend fun ensureCached(url: String): Boolean

    /**
     * Atomically persists raw encoded image [bytes] already read from another cache without
     * issuing a network request. Rejects empty or non-image payloads.
     */
    suspend fun tryPromoteBytes(
        url: String,
        bytes: ByteArray,
    ): Boolean

    /**
     * Deletes persisted artwork files not referenced by any URL in [activeUrls]. Returns the
     * number of removed files.
     */
    suspend fun pruneOrphans(activeUrls: Set<String>): Int

    /** Total size in bytes occupied by persisted offline artwork files. */
    suspend fun totalSizeBytes(): Long
}

/**
 * Pure Kotlin canonical identity and storage key helpers for offline artwork deduplication.
 * Shared across `:domain`, `:media3`, `:composeApp`, and `:androidApp` (including KMP iOS targets).
 */
object OfflineArtworkKey {
    const val OFFLINE_ARTWORK_TARGET_PX = 800

    private const val HTTP_YTIMG_PREFIX = "http://i.ytimg.com/"
    private const val HTTPS_YTIMG_PREFIX = "https://i.ytimg.com/"
    private const val MIN_IMAGE_BYTES = 12

    private val YTIMG_VIDEO_ID_REGEX = Regex("/vi(?:_webp)?/([^/]+)/")
    private val GOOGLE_WH_REGEX = Regex("(^|-)w(\\d+)-h(\\d+)(?=-|$)")
    private val GOOGLE_S_REGEX = Regex("(^|-)s(\\d+)(?=-|$)")
    private val GSTATIC_SIZE_REGEX = Regex("-@\\d+(?=\\.[a-zA-Z0-9]+(?:$|\\?))")
    private val SIZE_SUFFIX_REGEX = Regex("=[^/]*$")

    private const val FNV_OFFSET_1: ULong = 0xcbf29ce484222325uL
    private const val FNV_OFFSET_2: ULong = 0x84222325cbf29ce4uL
    private const val FNV_PRIME: ULong = 0x100000001b3uL

    /** Trims [rawUrl] and upgrades legacy cleartext `http://i.ytimg.com/` URLs to HTTPS. */
    fun normalizeUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        return if (trimmed.startsWith(HTTP_YTIMG_PREFIX, ignoreCase = true)) {
            HTTPS_YTIMG_PREFIX + trimmed.substring(HTTP_YTIMG_PREFIX.length)
        } else {
            trimmed
        }
    }

    /**
     * Returns a resolution-independent identity string for an HTTP(S) artwork URL, or `null`
     * when [rawUrl] is blank or not HTTP(S).
     */
    fun identityKey(rawUrl: String): String? {
        val normalized = normalizeUrl(rawUrl)
        if (normalized.isBlank() ||
            (!normalized.startsWith("https://", ignoreCase = true) && !normalized.startsWith("http://", ignoreCase = true))
        ) {
            return null
        }
        YTIMG_VIDEO_ID_REGEX.find(normalized)?.groupValues?.getOrNull(1)?.let { videoId ->
            return "ytimg:$videoId"
        }
        if (isResizableGoogleHost(normalized)) {
            return "gimg:${SIZE_SUFFIX_REGEX.replace(normalized, "")}"
        }
        if (normalized.contains("gstatic.com", ignoreCase = true)) {
            return "gstatic:${GSTATIC_SIZE_REGEX.replace(normalized, "")}"
        }
        return normalized
    }

    /**
     * Returns a stable 32-character lowercase hex key derived from [identityKey] using two
     * independent 64-bit FNV-1a passes (128-bit key, pure Kotlin with no `java.security` dependency).
     */
    fun storageFileKey(rawUrl: String): String? {
        val identity = identityKey(rawUrl) ?: return null
        val h1 = fnv1a64(identity, FNV_OFFSET_1)
        val h2 = fnv1a64("#v2:$identity", FNV_OFFSET_2)
        return h1.toString(16).padStart(16, '0') + h2.toString(16).padStart(16, '0')
    }

    /**
     * Normalizes [rawUrl] and rewrites resizable Google/YouTube Music artwork dimensions to
     * [targetPx] (square) so persisted artwork stays crisp in the full player without downloading
     * oversized 2880px masters.
     */
    fun sizedDownloadUrl(
        rawUrl: String,
        targetPx: Int = OFFLINE_ARTWORK_TARGET_PX,
    ): String? {
        val url = normalizeUrl(rawUrl)
        if (url.isBlank() ||
            (!url.startsWith("https://", ignoreCase = true) && !url.startsWith("http://", ignoreCase = true))
        ) {
            return null
        }
        if (targetPx <= 0 || !isResizableGoogleHost(url)) {
            return url
        }
        val eqIndex = url.lastIndexOf('=')
        val slashIndex = url.lastIndexOf('/')
        if (eqIndex <= slashIndex || eqIndex == url.lastIndex) return url

        val base = url.substring(0, eqIndex + 1)
        val spec = url.substring(eqIndex + 1)

        val whMatch = GOOGLE_WH_REGEX.find(spec)
        if (whMatch != null) {
            val prefix = whMatch.groupValues[1]
            return base + spec.replaceRange(whMatch.range, "${prefix}w$targetPx-h$targetPx")
        }
        val sMatch = GOOGLE_S_REGEX.find(spec)
        if (sMatch != null) {
            val prefix = sMatch.groupValues[1]
            return base + spec.replaceRange(sMatch.range, "${prefix}s$targetPx")
        }
        return url
    }

    /** Verifies basic magic bytes for JPEG, PNG, WebP, GIF, or AVIF/HEIF payloads. */
    fun isValidImageBytes(bytes: ByteArray): Boolean {
        if (bytes.size < MIN_IMAGE_BYTES) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        // JPEG: FF D8 FF
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true
        // PNG: 89 50 4E 47
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return true
        // GIF: "GIF8"
        if (b0 == 'G'.code && b1 == 'I'.code && b2 == 'F'.code && b3 == '8'.code) return true
        // WebP: "RIFF"...."WEBP"
        if (b0 == 'R'.code && b1 == 'I'.code && b2 == 'F'.code && b3 == 'F'.code &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()
        ) {
            return true
        }
        // AVIF / HEIF / ISO BMFF: ...."ftyp"
        if (bytes[4] == 'f'.code.toByte() &&
            bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() &&
            bytes[7] == 'p'.code.toByte()
        ) {
            return true
        }
        return false
    }

    private fun isResizableGoogleHost(url: String): Boolean =
        url.contains("googleusercontent.com", ignoreCase = true) ||
            url.contains("ggpht.com", ignoreCase = true)

    private fun fnv1a64(
        input: String,
        offsetBasis: ULong,
    ): ULong {
        var hash = offsetBasis
        val utf8 = input.encodeToByteArray()
        for (byte in utf8) {
            hash = hash xor (byte.toInt() and 0xFF).toULong()
            hash *= FNV_PRIME
        }
        return hash
    }
}
