package org.simpmusic.lyrics

import com.maxrave.domain.data.model.metadata.Lyrics
import com.maxrave.domain.lyrics.LyricsContentQualityGuard
import com.maxrave.domain.lyrics.LyricsIdentityGuard
import com.maxrave.domain.lyrics.LyricsInstrumentalDetector
import com.maxrave.domain.lyrics.LyricsMetadataMatcher
import com.maxrave.ktorext.curl.CurlLogger
import com.maxrave.ktorext.crypto.Hmac
import com.maxrave.ktorext.crypto.HmacUri
import com.maxrave.logger.Logger
import io.ktor.client.call.body
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import org.simpmusic.lyrics.am.AMAlbumResource
import org.simpmusic.lyrics.am.AMArtistResource
import org.simpmusic.lyrics.am.AMSearchResponse
import org.simpmusic.lyrics.am.AMSongResource
import org.simpmusic.lyrics.am.AMSongWithAlbum
import org.simpmusic.lyrics.am.parseAMHlsVariants
import org.simpmusic.lyrics.am.pickAMRendition
import org.simpmusic.lyrics.models.request.LyricsBody
import org.simpmusic.lyrics.models.request.TranslatedLyricsBody
import org.simpmusic.lyrics.models.response.BaseResponse
import org.simpmusic.lyrics.models.response.BetterLyricsResponse
import org.simpmusic.lyrics.models.response.LrclibObject
import org.simpmusic.lyrics.models.response.LyricsResponse
import org.simpmusic.lyrics.models.response.NetEaseLyricResponse
import org.simpmusic.lyrics.models.response.NetEaseSearchResponse
import org.simpmusic.lyrics.models.response.NetEaseSong
import org.simpmusic.lyrics.models.response.PaxsenixLyricsResponse
import org.simpmusic.lyrics.models.response.TranslatedLyricsResponse
import org.simpmusic.lyrics.models.response.UnisonApiEnvelope
import org.simpmusic.lyrics.models.response.UnisonLyricsData
import org.simpmusic.lyrics.parser.extractLrcEmbeddedMetadata
import org.simpmusic.lyrics.parser.extractTtmlEmbeddedMetadata
import org.simpmusic.lyrics.parser.parseLrclibLyrics
import org.simpmusic.lyrics.parser.parseNetEaseYrcLyrics
import org.simpmusic.lyrics.parser.parsePaxsenixLyrics
import org.simpmusic.lyrics.parser.parseRichSyncLyrics
import org.simpmusic.lyrics.parser.parseSyncedLyrics
import org.simpmusic.lyrics.parser.parseTtmlLyrics
import org.simpmusic.lyrics.parser.parseUnsyncedLyrics
import kotlin.math.abs

private const val TAG = "SimpMusicLyricsClient"
private const val MAX_DEDUPE_CACHE_ENTRIES = 256
internal const val DEFAULT_RATE_LIMIT_COOLDOWN_MS = 45_000L
internal const val MIN_RATE_LIMIT_COOLDOWN_MS = 10_000L
internal const val MAX_RATE_LIMIT_COOLDOWN_MS = 120_000L

@OptIn(ExperimentalTime::class)
internal fun defaultNowMs(): Long = Clock.System.now().toEpochMilliseconds()

internal fun parseRetryAfterCooldownMs(
    retryAfterHeader: String?,
    defaultMs: Long = DEFAULT_RATE_LIMIT_COOLDOWN_MS,
    minMs: Long = MIN_RATE_LIMIT_COOLDOWN_MS,
    maxMs: Long = MAX_RATE_LIMIT_COOLDOWN_MS,
): Long {
    val seconds = retryAfterHeader?.trim()?.toLongOrNull() ?: return defaultMs
    if (seconds <= 0L) return defaultMs
    return (seconds * 1_000L).coerceIn(minMs, maxMs)
}

internal class RateLimitCooldown(
    private val clockMs: () -> Long = ::defaultNowMs,
) {
    private var rateLimitedUntilMs: Long = 0L

    fun isCoolingDown(): Boolean = clockMs() < rateLimitedUntilMs

    fun remainingMs(): Long = (rateLimitedUntilMs - clockMs()).coerceAtLeast(0L)

    fun activate(retryAfterHeader: String? = null): Long {
        val cooldownMs = parseRetryAfterCooldownMs(retryAfterHeader)
        rateLimitedUntilMs = clockMs() + cooldownMs
        return cooldownMs
    }

    fun clear() {
        rateLimitedUntilMs = 0L
    }
}

private val CLIENT_TOLERANT_JSON =
    Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

sealed interface LrclibSearchResult {
    data class Found(
        val lyrics: org.simpmusic.lyrics.domain.Lyrics,
    ) : LrclibSearchResult

    data object ConfirmedInstrumental : LrclibSearchResult

    data object NotFound : LrclibSearchResult
}

sealed interface NetEaseSearchResult {
    data class Found(
        val lyrics: org.simpmusic.lyrics.domain.Lyrics,
    ) : NetEaseSearchResult

    data object ConfirmedInstrumental : NetEaseSearchResult

    data object NotFound : NetEaseSearchResult
}

sealed interface UnisonSearchResult {
    data class Found(
        val lyrics: org.simpmusic.lyrics.domain.Lyrics,
        val videoId: String,
        val submitterDisplayName: String? = null,
        val submitterKeyId: String? = null,
        val requiresVerification: Boolean = false,
    ) : UnisonSearchResult

    data object NotFound : UnisonSearchResult
}

sealed interface PaxsenixSearchResult {
    data class Found(
        val lyrics: org.simpmusic.lyrics.domain.Lyrics,
        /** Raw Apple Music TTML (when synced) so native embedded translations can be extracted. */
        val ttmlContent: String? = null,
    ) : PaxsenixSearchResult

    data object NotFound : PaxsenixSearchResult
}

/** An error the SimpMusic Lyrics API answered with; [code] 404 means nobody has added that song yet. */
class SimpMusicLyricsApiException(
    val code: Int,
    message: String,
) : Exception(message)

private inline fun <T> suspendRunCatching(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

class SimpMusicLyricsClient(
    private val lyricsService: SimpMusicLyrics = SimpMusicLyrics(),
    clockMs: () -> Long = ::defaultNowMs,
) {
    private val algorithm = ""

    private val hmacService = Hmac("HmacSHA256", "simpmusic-lyrics")

    // Guards the shared insert/rate-limit/dedupe state below: this client is shared across callers.
    private val stateMutex = Mutex()

    private val inFlightLyricsInserts = mutableSetOf<String>()
    private val submittedLyricsByVideoId = LinkedHashMap<String, Pair<Int, LyricsResponse>>()

    private val rateLimitCooldown = RateLimitCooldown(clockMs)

    private val inFlightTranslatedInserts = mutableSetOf<Pair<String, String>>()
    private val submittedTranslatedByKey = LinkedHashMap<Pair<String, String>, Pair<Int, TranslatedLyricsResponse>>()

    private suspend fun ensureNotRateLimited() {
        val remainingMs = stateMutex.withLock { rateLimitCooldown.remainingMs() }
        if (remainingMs > 0L) {
            val remainingSec = (remainingMs + 999L) / 1_000L
            throw SimpMusicLyricsApiException(429, "SimpMusic rate-limited (cooldown ${remainingSec}s remaining)")
        }
    }

    suspend fun getLyrics(videoId: String): Result<List<LyricsResponse>> =
        suspendRunCatching {
            ensureNotRateLimited()
            lyricsService.findLyricsByVideoId(videoId).bodyOrThrow<List<LyricsResponse>>()
        }

    suspend fun getTranslatedLyrics(
        videoId: String,
        language: String,
    ): Result<TranslatedLyricsResponse> =
        suspendRunCatching {
            if (language.length != 2) {
                throw IllegalArgumentException("Language code must be a 2-letter code")
            }
            ensureNotRateLimited()
            lyricsService.findTranslatedLyrics(videoId, language).bodyOrThrow<TranslatedLyricsResponse>()
        }

    suspend fun translateLyricsFree(
        lyrics: com.maxrave.domain.data.model.metadata.Lyrics,
        targetLanguage: String,
    ): Result<com.maxrave.domain.lyrics.LyricsTranslationResult> =
        suspendRunCatching {
            lyricsService.translateLyricsFree(lyrics, targetLanguage)
        }

    suspend fun fetchLetrasTranslation(
        songTitle: String,
        artistName: String,
        lyrics: com.maxrave.domain.data.model.metadata.Lyrics,
        targetLanguage: String,
    ): Result<com.maxrave.domain.lyrics.LyricsTranslationResult.Translated?> =
        suspendRunCatching {
            lyricsService.fetchLetrasTranslation(songTitle, artistName, lyrics, targetLanguage)
        }

    suspend fun fetchVagalumeTranslation(
        songTitle: String,
        artistName: String,
        lyrics: com.maxrave.domain.data.model.metadata.Lyrics,
        targetLanguage: String,
    ): Result<com.maxrave.domain.lyrics.LyricsTranslationResult.Translated?> =
        suspendRunCatching {
            lyricsService.fetchVagalumeTranslation(songTitle, artistName, lyrics, targetLanguage)
        }

    suspend fun insertLyrics(lyricsBody: LyricsBody): Result<LyricsResponse> =
        suspendRunCatching {
            val contentHash =
                arrayOf(lyricsBody.plainLyric, lyricsBody.syncedLyrics, lyricsBody.richSyncLyrics).contentHashCode()
            var claimed = false
            stateMutex.withLock {
                if (rateLimitCooldown.isCoolingDown()) {
                    val remainingSec = (rateLimitCooldown.remainingMs() + 999L) / 1_000L
                    throw SimpMusicLyricsApiException(429, "SimpMusic rate-limited (cooldown ${remainingSec}s remaining)")
                }
                val alreadySubmitted = submittedLyricsByVideoId[lyricsBody.videoId]
                if (alreadySubmitted != null && alreadySubmitted.first == contentHash) {
                    return@suspendRunCatching alreadySubmitted.second
                }
                if (!inFlightLyricsInserts.add(lyricsBody.videoId)) {
                    throw IllegalStateException("Already inserting lyrics, please wait until the current operation is complete.")
                }
                claimed = true
            }
            try {
                val hmacTimestamp =
                    hmacService.getMacTimestampPair(
                        HmacUri.BASE_HMAC_URI,
                    )
                val response = lyricsService.insertLyrics(lyricsBody, hmacTimestamp).bodyOrThrow<LyricsResponse>()
                stateMutex.withLock {
                    if (submittedLyricsByVideoId.size >= MAX_DEDUPE_CACHE_ENTRIES &&
                        !submittedLyricsByVideoId.containsKey(lyricsBody.videoId)
                    ) {
                        submittedLyricsByVideoId.keys.firstOrNull()?.let { submittedLyricsByVideoId.remove(it) }
                    }
                    submittedLyricsByVideoId[lyricsBody.videoId] = contentHash to response
                }
                response
            } finally {
                if (claimed) {
                    stateMutex.withLock {
                        inFlightLyricsInserts.remove(lyricsBody.videoId)
                    }
                }
            }
        }

    suspend fun insertTranslatedLyrics(translatedLyricsBody: TranslatedLyricsBody): Result<TranslatedLyricsResponse> =
        suspendRunCatching {
            if (translatedLyricsBody.language.length != 2) {
                throw IllegalArgumentException("Language code must be a 2-letter code")
            }
            val key = translatedLyricsBody.videoId to translatedLyricsBody.language
            val contentHash = translatedLyricsBody.translatedLyric.hashCode()
            var claimed = false
            stateMutex.withLock {
                if (rateLimitCooldown.isCoolingDown()) {
                    val remainingSec = (rateLimitCooldown.remainingMs() + 999L) / 1_000L
                    throw SimpMusicLyricsApiException(429, "SimpMusic rate-limited (cooldown ${remainingSec}s remaining)")
                }
                val alreadySubmitted = submittedTranslatedByKey[key]
                if (alreadySubmitted != null && alreadySubmitted.first == contentHash) {
                    return@suspendRunCatching alreadySubmitted.second
                }
                if (!inFlightTranslatedInserts.add(key)) {
                    throw IllegalStateException("Already inserting translated lyrics, please wait until the current operation is complete.")
                }
                claimed = true
            }
            try {
                val hmacTimestamp =
                    hmacService.getMacTimestampPair(
                        HmacUri.TRANSLATED_HMAC_URI,
                    )
                val response =
                    lyricsService.insertTranslatedLyrics(translatedLyricsBody, hmacTimestamp).bodyOrThrow<TranslatedLyricsResponse>()
                stateMutex.withLock {
                    if (submittedTranslatedByKey.size >= MAX_DEDUPE_CACHE_ENTRIES &&
                        !submittedTranslatedByKey.containsKey(key)
                    ) {
                        submittedTranslatedByKey.keys.firstOrNull()?.let { submittedTranslatedByKey.remove(it) }
                    }
                    submittedTranslatedByKey[key] = contentHash to response
                }
                response
            } finally {
                if (claimed) {
                    stateMutex.withLock {
                        inFlightTranslatedInserts.remove(key)
                    }
                }
            }
        }

    suspend fun voteLyrics(
        lyricsId: String,
        upvote: Boolean,
    ): Result<LyricsResponse> =
        suspendRunCatching {
            val hmacTimestamp =
                hmacService.getMacTimestampPair(
                    HmacUri.VOTE_HMAC_URI,
                )
            lyricsService.voteLyrics(lyricsId, upvote, hmacTimestamp).bodyOrThrow<LyricsResponse>()
        }

    suspend fun voteTranslatedLyrics(
        translatedLyricsId: String,
        upvote: Boolean,
    ): Result<TranslatedLyricsResponse> =
        suspendRunCatching {
            val hmacTimestamp =
                hmacService.getMacTimestampPair(
                    HmacUri.VOTE_TRANSLATED_HMAC_URI,
                )
            lyricsService.voteTranslatedLyrics(translatedLyricsId, upvote, hmacTimestamp).bodyOrThrow<TranslatedLyricsResponse>()
        }

    suspend fun searchLrclibLyrics(
        q_track: String,
        q_artist: String,
        duration: Int?,
    ) = searchLrclibLyricsDetailed(q_track, q_artist, duration).map { outcome ->
        (outcome as? LrclibSearchResult.Found)?.lyrics
    }

    suspend fun searchLetrasLyrics(
        q_track: String,
        q_artist: String,
    ): Result<Lyrics?> =
        suspendRunCatching {
            lyricsService.fetchLetrasOriginalLyrics(
                songTitle = q_track,
                artistName = q_artist,
            )
        }

    suspend fun searchLrclibLyricsDetailed(
        q_track: String,
        q_artist: String,
        duration: Int?,
    ): Result<LrclibSearchResult> =
        suspendRunCatching {
            val validDuration = duration?.takeIf { it > 0 }
            val candidates = LyricsQueryNormalizer.buildQueryCandidates(q_track, q_artist)
            val deferredSyncedRecords = ArrayList<LrclibObject>(3)
            var plainFallbackRecord: LrclibObject? = null
            var confirmedInstrumental = false

            for ((track, artist) in candidates) {
                if (validDuration != null && track.isNotBlank() && artist.isNotBlank()) {
                    val exactResponse =
                        lyricsService.getLrclibLyricsExact(
                            trackName = track,
                            artistName = artist,
                            durationSeconds = validDuration,
                        )
                    if (exactResponse.status.value in 200..299) {
                        val exact = exactResponse.body<LrclibObject>()
                        val metaOk = lrclibMetadataMatches(exact, q_track, q_artist)
                        if (metaOk && exact.instrumental) {
                            return@suspendRunCatching LrclibSearchResult.ConfirmedInstrumental
                        }
                        if (metaOk && !exact.instrumental) {
                            val exactTitle = exact.trackName?.takeIf { it.isNotBlank() } ?: exact.name
                            val exactDurDiff = abs(exact.duration.toInt() - validDuration)
                            val editionOkForSync =
                                LyricsMetadataMatcher.editionsCompatibleForSync(
                                    expectedTitle = q_track,
                                    candidateTitle = exactTitle,
                                    candidateAlbum = exact.albumName,
                                    durationDiffSeconds = exactDurDiff,
                                )
                            if (editionOkForSync && (exact.hasWordSync || !exact.syncedLyrics.isNullOrBlank())) {
                                val overflowMs = lrclibSyncedOverflowMs(exact, validDuration)
                                val truncated = isLrclibSyncedLikelyTruncated(exact, validDuration)
                                if (overflowMs == 0L && !truncated) {
                                    parseLrclibLyrics(exact)?.let { return@suspendRunCatching LrclibSearchResult.Found(it) }
                                } else {
                                    // Defer overflowing (wrong video cut) or likely truncated LRC
                                    // so /api/search can surface a more complete timed record.
                                    deferredSyncedRecords.add(exact)
                                }
                            }
                            if (!exact.plainLyrics.isNullOrBlank() && plainFallbackRecord == null) {
                                plainFallbackRecord = exact
                            }
                        }
                    }
                }

                val rs =
                    buildList {
                        if (artist.isNotBlank()) {
                            val structuredResponse =
                                lyricsService.searchLrclibLyricsStructured(
                                    q_track = track,
                                    q_artist = artist,
                                )
                            if (structuredResponse.status.value in 200..299) {
                                addAll(structuredResponse.body<List<LrclibObject>>())
                            }
                        }
                    }.ifEmpty { null }
                val response =
                    if (rs == null) {
                        lyricsService.searchLrclibLyrics(
                            q_track = track,
                            q_artist = artist,
                        )
                    } else {
                        null
                    }
                val records =
                    when {
                        rs != null -> rs
                        response != null && response.status.value in 200..299 -> response.body<List<LrclibObject>>()
                        response != null && (response.status.value == 404 || response.status.value == 204) -> emptyList()
                        response != null -> {
                            if (deferredSyncedRecords.isEmpty() && plainFallbackRecord == null && !confirmedInstrumental) {
                                throw SimpMusicLyricsApiException(response.status.value, "LRCLIB failed: ${response.status.value}")
                            }
                            emptyList()
                        }
                        else -> emptyList()
                    }
                if (records.isNotEmpty()) {
                    val best =
                        selectLrclibLyricsRecord(
                            records = records,
                            duration = duration,
                            expectedTrack = q_track,
                            expectedArtist = q_artist,
                        )
                    if (best != null) {
                        val bestTitle = best.trackName?.takeIf { it.isNotBlank() } ?: best.name
                        val bestDurDiff = validDuration?.let { abs(best.duration.toInt() - it) }
                        val bestEditionOk =
                            LyricsMetadataMatcher.editionsCompatibleForSync(
                                expectedTitle = q_track,
                                candidateTitle = bestTitle,
                                candidateAlbum = best.albumName,
                                durationDiffSeconds = bestDurDiff,
                            )
                        val bestHasSync = bestEditionOk && (best.hasWordSync || !best.syncedLyrics.isNullOrBlank())
                        if (!bestHasSync) {
                            if (!best.plainLyrics.isNullOrBlank() && plainFallbackRecord == null) {
                                plainFallbackRecord = best
                            }
                        } else {
                            val overflowMs = lrclibSyncedOverflowMs(best, validDuration)
                            val truncated = isLrclibSyncedLikelyTruncated(best, validDuration)
                            if (overflowMs == 0L && !truncated) {
                                parseLrclibLyrics(best)?.let { return@suspendRunCatching LrclibSearchResult.Found(it) }
                            } else {
                                deferredSyncedRecords.add(best)
                                if (!best.plainLyrics.isNullOrBlank() && plainFallbackRecord == null) {
                                    plainFallbackRecord = best
                                }
                            }
                        }
                    } else if (hasMatchingInstrumentalRecord(records, validDuration, q_track, q_artist)) {
                        confirmedInstrumental = true
                    }
                }
            }

            if (confirmedInstrumental && deferredSyncedRecords.isEmpty() && plainFallbackRecord == null) {
                return@suspendRunCatching LrclibSearchResult.ConfirmedInstrumental
            }
            val bestDeferred =
                if (deferredSyncedRecords.isNotEmpty()) {
                    selectLrclibLyricsRecord(
                        records = deferredSyncedRecords,
                        duration = duration,
                        expectedTrack = q_track,
                        expectedArtist = q_artist,
                    ) ?: deferredSyncedRecords.firstOrNull()
                } else {
                    null
                }
            val plainCount = countLrclibPlainLines(plainFallbackRecord?.plainLyrics)
            val deferredSyncedCount = countLrclibSyncedLines(bestDeferred?.syncedLyrics)
            val preferCompletePlainOverTruncatedSync =
                bestDeferred != null &&
                    plainFallbackRecord != null &&
                    isLrclibSyncedLikelyTruncated(bestDeferred, validDuration) &&
                    plainCount >= 10 &&
                    deferredSyncedCount in 1 until (plainCount * 0.72).toInt()
            val chosen =
                if (preferCompletePlainOverTruncatedSync) {
                    plainFallbackRecord!!.copy(syncedLyrics = null, hasWordSync = false)
                } else {
                    bestDeferred ?: plainFallbackRecord
                }
            val chosenTitle = chosen?.trackName?.takeIf { it.isNotBlank() } ?: chosen?.name
            val chosenDurDiff = if (chosen != null && validDuration != null) abs(chosen.duration.toInt() - validDuration) else null
            val chosenSyncOk =
                chosen != null &&
                    LyricsMetadataMatcher.editionsCompatibleForSync(q_track, chosenTitle, chosen.albumName, chosenDurDiff)
            val normalizedChosen =
                if (chosen != null && !chosenSyncOk && !chosen.plainLyrics.isNullOrBlank()) {
                    chosen.copy(syncedLyrics = null, hasWordSync = false)
                } else {
                    chosen
                }
            normalizedChosen
                ?.let { parseLrclibLyrics(it) }
                ?.let { LrclibSearchResult.Found(it) }
                ?: LrclibSearchResult.NotFound
        }

    suspend fun searchBetterLyrics(
        q_track: String,
        q_artist: String,
        durationSeconds: Int?,
    ) = suspendRunCatching {
        val variant = LyricsMetadataMatcher.classifyTrackVariant(q_track)
        if (variant == com.maxrave.domain.lyrics.TrackVariantClass.NO_LYRICS_BY_NATURE ||
            variant == com.maxrave.domain.lyrics.TrackVariantClass.DERIVED_ALTERED
        ) {
            return@suspendRunCatching null
        }
        val validDuration = durationSeconds?.takeIf { it > 0 }
        val candidates = LyricsQueryNormalizer.buildQueryCandidates(q_track, q_artist)
        for ((track, artist) in candidates) {
            val response =
                lyricsService.searchBetterLyrics(
                    q_track = track,
                    q_artist = artist,
                    durationSeconds = validDuration,
                )
            when (response.status.value) {
                404, 204 -> Unit
                in 200..299 -> {
                    val ttml = response.body<BetterLyricsResponse>().ttml
                    if (!ttml.isNullOrBlank()) {
                        val ttmlMeta = extractTtmlEmbeddedMetadata(ttml)
                        val tagsContradict =
                            LyricsIdentityGuard.embeddedTagsContradictTrack(
                                embeddedTitle = ttmlMeta.title,
                                embeddedArtist = ttmlMeta.artist,
                                expectedTitle = q_track,
                                expectedArtist = q_artist,
                            )
                        val ttmlDurDiff =
                            if (validDuration != null && ttmlMeta.durationSeconds != null) {
                                abs(ttmlMeta.durationSeconds - validDuration)
                            } else {
                                null
                            }
                        val editionOk =
                            LyricsMetadataMatcher.editionsCompatibleForSync(
                                expectedTitle = q_track,
                                candidateTitle = ttmlMeta.title,
                                durationDiffSeconds = ttmlDurDiff,
                            )
                        val durationOk =
                            LyricsMetadataMatcher.durationsMatch(
                                expectedSeconds = validDuration,
                                candidateSeconds = ttmlMeta.durationSeconds,
                                toleranceSeconds = LyricsMetadataMatcher.DEFAULT_SYNCED_DURATION_TOLERANCE_SECONDS,
                                rejectUnknownCandidateDuration = variant == com.maxrave.domain.lyrics.TrackVariantClass.PERFORMANCE,
                            )
                        if (!tagsContradict && editionOk && durationOk) {
                            return@suspendRunCatching ttml
                        }
                    }
                }
                else -> throw SimpMusicLyricsApiException(response.status.value, "BetterLyrics failed: ${response.status.value}")
            }
        }
        null
    }

    suspend fun fetchUnisonLyricsDetailed(
        videoId: String,
        q_track: String,
        q_artist: String,
        duration: Int?,
    ): Result<UnisonSearchResult> =
        suspendRunCatching {
            val validDuration = duration?.takeIf { it > 0 }
            if (videoId.isNotBlank()) {
                val byVideo = lyricsService.getUnisonLyricsByVideoId(videoId)
                when (byVideo.status.value) {
                    200 -> {
                        val envelope = CLIENT_TOLERANT_JSON.decodeFromString<UnisonApiEnvelope>(byVideo.bodyAsText())
                        val data = envelope.data
                        if (envelope.success && data != null) {
                            val parsed =
                                parseUnisonPayload(
                                    data = data,
                                    expectedTrack = q_track,
                                    expectedArtist = q_artist,
                                    durationSeconds = validDuration,
                                    matchedByVideoId = true,
                                    requestedVideoId = videoId,
                                )
                            if (parsed is UnisonSearchResult.Found) {
                                return@suspendRunCatching parsed
                            }
                        }
                    }
                    404, 204 -> Unit
                    else -> throw SimpMusicLyricsApiException(byVideo.status.value, "Unison failed: ${byVideo.status.value}")
                }
            }

            if (LyricsMetadataMatcher.classifyTrackVariant(q_track) == com.maxrave.domain.lyrics.TrackVariantClass.NO_LYRICS_BY_NATURE) {
                return@suspendRunCatching UnisonSearchResult.NotFound
            }

            val candidates = LyricsQueryNormalizer.buildQueryCandidates(q_track, q_artist)
            for ((track, artist) in candidates.take(2)) {
                if (track.isBlank() || artist.isBlank()) continue
                val byMeta = lyricsService.searchUnisonLyrics(track, artist, validDuration)
                when (byMeta.status.value) {
                    200 -> {
                        val envelope = CLIENT_TOLERANT_JSON.decodeFromString<UnisonApiEnvelope>(byMeta.bodyAsText())
                        val data = envelope.data
                        if (envelope.success && data != null) {
                            val parsed =
                                parseUnisonPayload(
                                    data = data,
                                    expectedTrack = q_track,
                                    expectedArtist = q_artist,
                                    durationSeconds = validDuration,
                                    matchedByVideoId = false,
                                    requestedVideoId = videoId,
                                )
                            if (parsed is UnisonSearchResult.Found) {
                                return@suspendRunCatching parsed
                            }
                        }
                    }
                    404, 204 -> Unit
                    else -> throw SimpMusicLyricsApiException(byMeta.status.value, "Unison search failed: ${byMeta.status.value}")
                }
            }
            UnisonSearchResult.NotFound
        }

    suspend fun searchNetEaseLyricsDetailed(
        q_track: String,
        q_artist: String,
        duration: Int?,
    ): Result<NetEaseSearchResult> =
        suspendRunCatching {
            if (LyricsInstrumentalDetector.isExplicitlyInstrumentalTitle(q_track)) {
                return@suspendRunCatching NetEaseSearchResult.NotFound
            }
            val validDuration = duration?.takeIf { it > 0 }
            val candidates = LyricsQueryNormalizer.buildQueryCandidates(q_track, q_artist)
            val rankedPool = LinkedHashMap<Long, Pair<NetEaseSong, Boolean>>(4)

            for ((track, artist) in candidates.take(2)) {
                val query = "$track $artist".trim()
                if (query.isBlank()) continue
                val searchRes = lyricsService.searchNetEaseSongs(query = query, limit = 8)
                if (searchRes.status.value !in 200..299) {
                    if (searchRes.status.value == 404) continue
                    throw SimpMusicLyricsApiException(searchRes.status.value, "NetEase search failed: ${searchRes.status.value}")
                }
                val parsedSearch =
                    CLIENT_TOLERANT_JSON.decodeFromString<NetEaseSearchResponse>(searchRes.bodyAsText())
                val songs = parsedSearch.result?.songs.orEmpty()
                val matched =
                    rankNetEaseCandidates(
                        songs = songs,
                        expectedTrack = q_track,
                        expectedArtist = q_artist,
                        durationSeconds = validDuration,
                    )
                for ((song, allowSynced) in matched) {
                    val prev = rankedPool[song.id]
                    if (prev == null || (allowSynced && !prev.second)) {
                        rankedPool[song.id] = song to allowSynced
                    }
                }
                if (rankedPool.values.any { it.second }) break
            }

            if (rankedPool.isEmpty()) {
                return@suspendRunCatching NetEaseSearchResult.NotFound
            }

            var sawConfirmedInstrumental = false
            for ((song, allowSynced) in rankedPool.values.take(2)) {
                val lyricRes = lyricsService.getNetEaseLyrics(song.id)
                if (lyricRes.status.value !in 200..299) continue
                val lyricPayload =
                    CLIENT_TOLERANT_JSON.decodeFromString<NetEaseLyricResponse>(lyricRes.bodyAsText())
                val durDiff =
                    validDuration?.let { exp ->
                        val candSec = ((song.duration + 500L) / 1000L).toInt()
                        abs(candSec - exp)
                    }
                val durationCompatibleForInstrumental = durDiff == null || durDiff <= 5
                val isInstrumentalPayload =
                    (lyricPayload.nolyric == true && lyricPayload.yrc?.lyric.isNullOrBlank() && lyricPayload.lrc?.lyric.isNullOrBlank()) ||
                        LyricsContentQualityGuard.isInstrumentalPlaceholderText(lyricPayload.lrc?.lyric) ||
                        LyricsContentQualityGuard.isInstrumentalPlaceholderText(lyricPayload.yrc?.lyric)
                if (isInstrumentalPayload) {
                    if (durationCompatibleForInstrumental) {
                        sawConfirmedInstrumental = true
                    }
                    continue
                }
                val parsed = parseNetEaseLyricPayload(lyricPayload, allowSynced = allowSynced) ?: continue
                val parsedText = parsed.lyrics?.lines?.joinToString("\n") { it.words }
                if (LyricsContentQualityGuard.isInstrumentalPlaceholderText(parsedText)) {
                    if (durationCompatibleForInstrumental) {
                        sawConfirmedInstrumental = true
                    }
                    continue
                }
                return@suspendRunCatching NetEaseSearchResult.Found(parsed)
            }

            if (sawConfirmedInstrumental) {
                NetEaseSearchResult.ConfirmedInstrumental
            } else {
                NetEaseSearchResult.NotFound
            }
        }

    suspend fun searchAMArtist(
        name: String,
        limit: Int = 5,
    ): Result<List<AMArtistResource>> =
        runCatching {
            val response = lyricsService.searchAMArtist(name, limit)
            if (response.status.value !in 200..299) {
                throw Exception("AM search failed: ${response.status.value}")
            }
            val parsed = response.body<AMSearchResponse>()
            val resources = parsed.resources?.artists.orEmpty()
            // Keep the search ranking from results.data; fall back to the resources map order.
            parsed.results
                ?.artists
                ?.data
                ?.mapNotNull { resources[it.id] }
                ?: resources.values.toList()
        }

    /**
     * Fetch a single artist by id, including [AMEditorialArtwork] (name-logo PNG) and keyColor.
     * Returns null when the id is not present in the response.
     */
    suspend fun getAMArtist(id: String): Result<AMArtistResource?> =
        runCatching {
            val response = lyricsService.getAMArtist(id)
            if (response.status.value !in 200..299) {
                throw Exception("AM artist fetch failed: ${response.status.value}")
            }
            response
                .body<AMSearchResponse>()
                .resources
                ?.artists
                ?.get(id)
        }

    /**
     * Search the AM catalog for albums, ranked the way AM ranked them. Each result already carries
     * its animated artwork when it has one, so the caller needs no follow-up request.
     */
    suspend fun searchAMAlbum(
        query: String,
        limit: Int = 5,
    ): Result<List<AMAlbumResource>> =
        runCatching {
            val response = lyricsService.searchAMAlbum(query, limit)
            if (response.status.value !in 200..299) {
                throw Exception("AM album search failed: ${response.status.value}")
            }
            val parsed = response.body<AMSearchResponse>()
            val resources = parsed.resources?.albums.orEmpty()
            // Keep the search ranking from results.data; fall back to the resources map order.
            parsed.results
                ?.albums
                ?.data
                ?.mapNotNull { resources[it.id] }
                ?: resources.values.toList()
        }

    /**
     * Tracks reached by title, each paired with the album it appears on.
     *
     * The pairing comes from `relationships.albums`, never from the flat `resources.albums` map:
     * that map holds every album any hit belongs to, so reading an album out of it directly
     * attaches whichever release happens to carry artwork to whatever track was searched for.
     * Order follows the search ranking; the caller still decides which hit is the right track.
     */
    suspend fun searchAMSongsWithAlbums(
        query: String,
        limit: Int = 5,
    ): Result<List<AMSongWithAlbum>> =
        runCatching {
            val response = lyricsService.searchAMSongs(query, limit)
            if (response.status.value !in 200..299) {
                throw Exception("AM song search failed: ${response.status.value}")
            }
            val parsed = response.body<AMSearchResponse>()
            val songs = parsed.resources?.songs.orEmpty()
            val albums = parsed.resources?.albums.orEmpty()
            val ranked =
                parsed.results
                    ?.songs
                    ?.data
                    ?.mapNotNull { songs[it.id] }
                    ?: songs.values.toList()
            ranked.mapNotNull { song ->
                val albumId =
                    song.relationships
                        ?.albums
                        ?.data
                        ?.firstOrNull()
                        ?.id
                val album = albumId?.let { albums[it] } ?: return@mapNotNull null
                AMSongWithAlbum(
                    songName = song.attributes?.name,
                    artistName = song.attributes?.artistName,
                    durationInMillis = song.attributes?.durationInMillis,
                    album = album,
                )
            }
        }

    /**
     * Resolve an animated-artwork master playlist down to the single rendition worth playing, and
     * return its media-playlist url.
     *
     * Doing this here rather than leaving it to the player is what makes the two platforms agree:
     * mpv defaults to `--hls-bitrate=max` and would take the top of the ladder — on a measured
     * artwork that is 2048x2732 10-bit HEVC at 20 Mbps, 52 MB for a 22-second loop — while
     * ExoPlayer would pick by its own bandwidth estimate. Handing both a chosen rendition removes
     * the question. Returns null when the url is not a master playlist.
     */
    suspend fun selectAMRendition(
        masterUrl: String,
        minWidth: Int,
    ): Result<String?> =
        runCatching {
            val response = lyricsService.fetchAMHlsPlaylist(masterUrl)
            if (response.status.value !in 200..299) {
                throw Exception("AM playlist fetch failed: ${response.status.value}")
            }
            parseAMHlsVariants(response.bodyAsText(), masterUrl)
                .pickAMRendition(minWidth)
                ?.uri
        }

    suspend fun searchPaxsenixLyricsDetailed(
        q_track: String,
        q_artist: String,
        durationSeconds: Int?,
    ): Result<PaxsenixSearchResult> =
        suspendRunCatching {
            val validDuration = durationSeconds?.takeIf { it > 0 }
            val candidates = LyricsQueryNormalizer.buildQueryCandidates(q_track, q_artist)
            val rankedSongs = LinkedHashMap<String, Pair<AMSongResource, Boolean>>(8)

            for ((track, artist) in candidates) {
                if (track.isBlank()) continue
                val query = if (artist.isBlank()) track else "$track $artist"
                val response = lyricsService.searchAMSongs(query = query, limit = 6)
                if (response.status.value !in 200..299) {
                    if (response.status.value == 404 || response.status.value == 204) continue
                    if (rankedSongs.isEmpty()) {
                        throw SimpMusicLyricsApiException(response.status.value, "Apple Music search failed: ${response.status.value}")
                    }
                    continue
                }
                val parsed = CLIENT_TOLERANT_JSON.decodeFromString<AMSearchResponse>(response.bodyAsText())
                val songMap = parsed.resources?.songs.orEmpty()
                val ordered =
                    parsed.results
                        ?.songs
                        ?.data
                        ?.mapNotNull { songMap[it.id] }
                        ?: songMap.values.toList()
                for (entry in rankAMSongsForLyrics(ordered, q_track, q_artist, validDuration)) {
                    if (!rankedSongs.containsKey(entry.first.id)) {
                        rankedSongs[entry.first.id] = entry
                    }
                }
                if (rankedSongs.values.any { it.second }) break
            }

            if (rankedSongs.isEmpty()) {
                return@suspendRunCatching PaxsenixSearchResult.NotFound
            }

            for ((song, allowSynced) in rankedSongs.values.take(2)) {
                val lyricResponse = lyricsService.getPaxsenixAppleMusicLyrics(song.id)
                when (lyricResponse.status.value) {
                    404, 204 -> continue
                    !in 200..299 -> continue
                }
                val body = lyricResponse.bodyAsText()
                if (body.isBlank()) continue
                val payload = CLIENT_TOLERANT_JSON.decodeFromString<PaxsenixLyricsResponse>(body)
                val parsed = parsePaxsenixLyrics(payload) ?: continue
                val text = parsed.lyrics?.lines?.joinToString("\n") { it.words }
                if (LyricsContentQualityGuard.isInstrumentalPlaceholderText(text)) continue
                val finalLyrics =
                    if (!allowSynced && parsed.lyrics?.syncType != "UNSYNCED") {
                        parsed.copy(
                            lyrics =
                                parsed.lyrics?.copy(
                                    syncType = "UNSYNCED",
                                    lines = parsed.lyrics?.lines?.map { it.copy(startTimeMs = "0", endTimeMs = "0") },
                                ),
                        )
                    } else {
                        parsed
                    }
                if (!finalLyrics.lyrics?.lines.isNullOrEmpty()) {
                    return@suspendRunCatching PaxsenixSearchResult.Found(
                        lyrics = finalLyrics,
                        ttmlContent = payload.ttmlContent?.takeIf { allowSynced && it.isNotBlank() },
                    )
                }
            }
            PaxsenixSearchResult.NotFound
        }

    private suspend inline fun <reified T> HttpResponse.bodyOrThrow(): T {
        if (this.status.value == 429) {
            val retryAfter = this.headers[HttpHeaders.RetryAfter]
            val cooldownMs = stateMutex.withLock { rateLimitCooldown.activate(retryAfter) }
            Logger.w(TAG, "Too many requests: 429 (cooldown=${cooldownMs / 1_000L}s, retryAfter=$retryAfter)")
            throw SimpMusicLyricsApiException(429, "Too many requests, please try again later (cooldown ${cooldownMs / 1_000L}s)")
        } else if (this.status.value in 200..299) {
            stateMutex.withLock { rateLimitCooldown.clear() }
        }
        try {
            val data = body<BaseResponse<T>>()
            if (data.error != null) {
                val error = data.error
                val message = "Error response: ${error.reason} (code: ${error.code})"
                // 404 is the normal answer for a song nobody has added lyrics for, not a failure.
                if (error.code == 404) {
                    Logger.d(TAG, message)
                } else if (error.code == 429) {
                    val cooldownMs = stateMutex.withLock { rateLimitCooldown.activate(this.headers[HttpHeaders.RetryAfter]) }
                    Logger.w(TAG, "$message (cooldown=${cooldownMs / 1_000L}s)")
                } else {
                    Logger.e(TAG, message)
                }
                throw SimpMusicLyricsApiException(error.code, message)
            }
            return data.data ?: throw Exception("Response data is null")
        } catch (e: Exception) {
            throw e
        }
    }
}

internal fun lrclibMetadataMatches(
    record: LrclibObject,
    expectedTrack: String?,
    expectedArtist: String?,
): Boolean {
    if (!expectedTrack.isNullOrBlank()) {
        val candTitle = record.trackName?.takeIf { it.isNotBlank() } ?: record.name
        if (!LyricsMetadataMatcher.titlesMatch(expectedTrack, candTitle)) return false
    }
    if (!expectedArtist.isNullOrBlank() && !record.artistName.isNullOrBlank()) {
        if (!LyricsMetadataMatcher.artistsMatch(expectedArtist, record.artistName, expectedTrack)) return false
    }
    val embeddedMeta = extractLrcEmbeddedMetadata(record.syncedLyrics)
    if (LyricsIdentityGuard.embeddedTagsContradictTrack(
            embeddedTitle = embeddedMeta.title,
            embeddedArtist = embeddedMeta.artist,
            expectedTitle = expectedTrack,
            expectedArtist = expectedArtist,
        )
    ) {
        return false
    }
    return true
}

internal fun hasMatchingInstrumentalRecord(
    records: List<LrclibObject>,
    duration: Int?,
    expectedTrack: String?,
    expectedArtist: String?,
): Boolean {
    val validDuration = duration?.takeIf { it > 0 }
    return records.any { candidate ->
        candidate.instrumental &&
            lrclibMetadataMatches(candidate, expectedTrack, expectedArtist) &&
            (validDuration == null || abs(candidate.duration.toInt() - validDuration) <= 10)
    }
}

private val LRCLIB_LINE_TS_REGEX = Regex("""^\[(\d{1,3}):(\d{2})(?:\.(\d{1,3}))?\]\s*(.*)$""")
private const val LRCLIB_SUNG_OVERFLOW_TOLERANCE_MS = 300L
private const val LRCLIB_ANY_OVERFLOW_TOLERANCE_MS = 1_500L
private const val LRCLIB_TRUNCATED_MIN_DURATION_SEC = 90
private const val LRCLIB_TRUNCATED_COVERAGE_THRESHOLD = 0.68

internal data class LrclibTimingMetrics(
    val overflowMs: Long,
    val maxSungStartMs: Long,
)

internal fun analyzeLrclibTiming(
    record: LrclibObject,
    durationSeconds: Int?,
): LrclibTimingMetrics {
    val validDuration = durationSeconds?.takeIf { it > 0 }
    val synced = record.syncedLyrics
    if (synced.isNullOrBlank()) return LrclibTimingMetrics(overflowMs = 0L, maxSungStartMs = 0L)

    var maxSungStartMs = 0L
    var maxAnyStartMs = 0L

    for (rawLine in synced.lineSequence()) {
        val match = LRCLIB_LINE_TS_REGEX.matchEntire(rawLine.trim()) ?: continue
        val minutes = match.groupValues[1].toLongOrNull() ?: continue
        val seconds = match.groupValues[2].toLongOrNull() ?: continue
        val fracRaw = match.groupValues[3]
        val millis =
            when (fracRaw.length) {
                0 -> 0L
                1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                else -> fracRaw.take(3).toLongOrNull() ?: 0L
            }
        val tsMs = minutes * 60_000L + seconds * 1_000L + millis
        if (tsMs > maxAnyStartMs) maxAnyStartMs = tsMs
        if (match.groupValues[4].isNotBlank() && tsMs > maxSungStartMs) {
            maxSungStartMs = tsMs
        }
    }

    val overflowMs =
        if (validDuration == null) {
            0L
        } else {
            val durationMs = validDuration * 1_000L
            val sungOverflow = (maxSungStartMs - (durationMs + LRCLIB_SUNG_OVERFLOW_TOLERANCE_MS)).coerceAtLeast(0L)
            val anyOverflow = (maxAnyStartMs - (durationMs + LRCLIB_ANY_OVERFLOW_TOLERANCE_MS)).coerceAtLeast(0L)
            maxOf(sungOverflow, anyOverflow)
        }
    return LrclibTimingMetrics(overflowMs = overflowMs, maxSungStartMs = maxSungStartMs)
}

/**
 * Returns `0L` when the LRCLIB record's synced timestamps fit cleanly inside [durationSeconds],
 * or a positive overflow magnitude in milliseconds when lines extend past the track's end
 * (e.g. a longer music-video LRC mistakenly uploaded against a shorter audio duration).
 */
internal fun lrclibSyncedOverflowMs(
    record: LrclibObject,
    durationSeconds: Int?,
): Long = analyzeLrclibTiming(record, durationSeconds).overflowMs

/**
 * Returns `true` when synced LRC lines appear to end far too early (< 68% of a >= 90s track)
 * or miss >28% of the substantive lines present in the record's own [LrclibObject.plainLyrics].
 */
internal fun isLrclibSyncedLikelyTruncated(
    record: LrclibObject,
    durationSeconds: Int?,
): Boolean {
    if (record.syncedLyrics.isNullOrBlank()) return false
    val plainCount = countLrclibPlainLines(record.plainLyrics)
    val syncedCount = countLrclibSyncedLines(record.syncedLyrics)
    if (plainCount >= 8 && syncedCount in 1 until (plainCount * 0.72).toInt()) {
        return true
    }
    val validDuration = durationSeconds?.takeIf { it >= LRCLIB_TRUNCATED_MIN_DURATION_SEC } ?: return false
    val maxSungStartMs = analyzeLrclibTiming(record, validDuration).maxSungStartMs
    return maxSungStartMs > 0L && maxSungStartMs < (validDuration * 1_000L * LRCLIB_TRUNCATED_COVERAGE_THRESHOLD).toLong()
}

internal fun countLrclibPlainLines(plainLyrics: String?): Int {
    if (plainLyrics.isNullOrBlank()) return 0
    return plainLyrics
        .lineSequence()
        .map { it.trim() }
        .count { line ->
            line.isNotEmpty() && !LyricsContentQualityGuard.isInstrumentalOnlyMarkerLine(line)
        }
}

internal fun countLrclibSyncedLines(syncedLyrics: String?): Int {
    if (syncedLyrics.isNullOrBlank()) return 0
    return syncedLyrics
        .lineSequence()
        .count { rawLine ->
            val match = LRCLIB_LINE_TS_REGEX.matchEntire(rawLine.trim()) ?: return@count false
            val text = match.groupValues[4].trim()
            text.isNotEmpty() && !LyricsContentQualityGuard.isInstrumentalOnlyMarkerLine(text)
        }
}

internal fun rankAMSongsForLyrics(
    songs: List<AMSongResource>,
    expectedTrack: String,
    expectedArtist: String,
    validDuration: Int?,
): List<Pair<AMSongResource, Boolean>> {
    val scored = ArrayList<Triple<AMSongResource, Boolean, Int>>(songs.size)
    for (song in songs) {
        val songName = song.attributes?.name?.takeIf { it.isNotBlank() } ?: continue
        val songArtist = song.attributes.artistName.orEmpty()
        if (LyricsInstrumentalDetector.isExplicitlyInstrumentalTitle(songName) ||
            songName.contains("伴奏") ||
            songName.contains("纯音乐") ||
            songName.contains("純音樂")
        ) {
            continue
        }
        if (!LyricsMetadataMatcher.titlesMatch(expectedTrack, songName)) continue
        if (expectedArtist.isNotBlank() &&
            songArtist.isNotBlank() &&
            !LyricsMetadataMatcher.artistsMatch(expectedArtist, songArtist, expectedTrack)
        ) {
            continue
        }
        val candDurationSec =
            song.attributes.durationInMillis
                ?.let { ((it + 500L) / 1000L).toInt() }
                ?.takeIf { it > 0 }
        val durDiff =
            if (validDuration != null && candDurationSec != null) {
                abs(candDurationSec - validDuration)
            } else {
                null
            }
        if (durDiff != null && durDiff > 10) continue

        val editionSyncedOk =
            LyricsMetadataMatcher.editionsCompatibleForSync(
                expectedTitle = expectedTrack,
                candidateTitle = songName,
                candidateAlbum = song.attributes.albumName,
                durationDiffSeconds = durDiff,
            )
        val allowSynced = editionSyncedOk && (durDiff == null || durDiff <= 5)
        scored.add(Triple(song, allowSynced, durDiff ?: 0))
    }
    return scored
        .sortedWith(
            compareBy<Triple<AMSongResource, Boolean, Int>>(
                { !it.second },
                { it.third },
            ),
        ).map { it.first to it.second }
}

private const val LRCLIB_SYNCED_DURATION_TOLERANCE_SECONDS = 5
private const val LRCLIB_TIGHT_JITTER_SECONDS = 2
private const val LRCLIB_PLAIN_DURATION_TOLERANCE_SECONDS = 10

internal fun selectLrclibLyricsRecord(
    records: List<LrclibObject>,
    duration: Int?,
    expectedTrack: String? = null,
    expectedArtist: String? = null,
): LrclibObject? {
    val validDuration = duration?.takeIf { it > 0 }
    val usable =
        records.filter { candidate ->
            !candidate.instrumental &&
                (!candidate.syncedLyrics.isNullOrBlank() || !candidate.plainLyrics.isNullOrBlank()) &&
                lrclibMetadataMatches(candidate, expectedTrack, expectedArtist)
        }
    if (usable.isEmpty()) return null

    val syncedCandidates =
        usable.filter { candidate ->
            val hasSync = candidate.hasWordSync || !candidate.syncedLyrics.isNullOrBlank()
            if (!hasSync) return@filter false
            val durDiff = validDuration?.let { abs(candidate.duration.toInt() - it) }
            val durOk = durDiff == null || durDiff <= LRCLIB_SYNCED_DURATION_TOLERANCE_SECONDS
            if (!durOk) return@filter false
            val candTitle = candidate.trackName?.takeIf { it.isNotBlank() } ?: candidate.name
            LyricsMetadataMatcher.editionsCompatibleForSync(
                expectedTitle = expectedTrack,
                candidateTitle = candTitle,
                candidateAlbum = candidate.albumName,
                durationDiffSeconds = durDiff,
            )
        }
    if (syncedCandidates.isNotEmpty()) {
        return syncedCandidates.minWith(
            compareBy<LrclibObject>(
                { lrclibSyncedOverflowMs(it, validDuration) > 0L },
                { isLrclibSyncedLikelyTruncated(it, validDuration) },
                { if (validDuration != null) abs(it.duration.toInt() - validDuration) > LRCLIB_TIGHT_JITTER_SECONDS else false },
                { !it.hasWordSync },
                { if (validDuration != null) abs(it.duration.toInt() - validDuration) else 0 },
                { lrclibSyncedOverflowMs(it, validDuration) },
                { -analyzeLrclibTiming(it, validDuration).maxSungStartMs },
            ),
        )
    }

    val plainPool =
        if (validDuration != null) {
            usable.filter { abs(it.duration.toInt() - validDuration) <= LRCLIB_PLAIN_DURATION_TOLERANCE_SECONDS }
        } else {
            usable
        }
    return plainPool
        .filter { !it.plainLyrics.isNullOrBlank() }
        .minByOrNull { if (validDuration != null) abs(it.duration.toInt() - validDuration) else 0 }
        ?.let { chosen ->
            if (chosen.hasWordSync || !chosen.syncedLyrics.isNullOrBlank()) {
                chosen.copy(syncedLyrics = null, hasWordSync = false)
            } else {
                chosen
            }
        }
}

private val RICH_TAG_DETECT_REGEX = Regex("""<\d{1,3}:\d{2}(?:[.:]\d{1,3})?>""")
private const val NETEASE_SYNCED_DURATION_TOLERANCE_SECONDS = 5
private const val NETEASE_PLAIN_DURATION_TOLERANCE_SECONDS = 10

internal fun parseUnisonPayload(
    data: UnisonLyricsData,
    expectedTrack: String,
    expectedArtist: String,
    durationSeconds: Int?,
    matchedByVideoId: Boolean,
    requestedVideoId: String,
): UnisonSearchResult {
    if (data.hidden) return UnisonSearchResult.NotFound
    if (data.variant != null && !data.variant.equals("primary", ignoreCase = true)) {
        return UnisonSearchResult.NotFound
    }
    if (data.lyrics.isBlank()) return UnisonSearchResult.NotFound

    val expectedVariant = LyricsMetadataMatcher.classifyTrackVariant(expectedTrack)
    val requireMetadataCheck =
        !matchedByVideoId ||
            data.matchedBy != null ||
            expectedVariant == com.maxrave.domain.lyrics.TrackVariantClass.DERIVED_ALTERED
    if (requireMetadataCheck) {
        if (LyricsInstrumentalDetector.isExplicitlyInstrumentalTitle(data.song)) {
            return UnisonSearchResult.NotFound
        }
        if (expectedTrack.isNotBlank() && data.song.isNotBlank() &&
            !LyricsMetadataMatcher.titlesMatch(expectedTrack, data.song)
        ) {
            return UnisonSearchResult.NotFound
        }
        if (expectedArtist.isNotBlank() && data.artist.isNotBlank() &&
            !LyricsMetadataMatcher.artistsMatch(expectedArtist, data.artist, expectedTrack)
        ) {
            return UnisonSearchResult.NotFound
        }
        if (!LyricsMetadataMatcher.editionsCompatibleForMatch(
                expectedTitle = expectedTrack,
                candidateTitle = data.song,
                candidateAlbum = data.album,
            )
        ) {
            return UnisonSearchResult.NotFound
        }
        if (!LyricsMetadataMatcher.editionsCompatibleForSync(
                expectedTitle = expectedTrack,
                candidateTitle = data.song,
                candidateAlbum = data.album,
                durationDiffSeconds = null,
            )
        ) {
            return UnisonSearchResult.NotFound
        }
    }

    val parsedLyrics =
        when (data.format.trim().lowercase()) {
            "ttml" -> parseTtmlLyrics(data.lyrics)
            "lrc" ->
                if (RICH_TAG_DETECT_REGEX.containsMatchIn(data.lyrics)) {
                    parseRichSyncLyrics(data.lyrics)
                } else {
                    parseSyncedLyrics(data.lyrics)
                }
            else -> parseUnsyncedLyrics(data.lyrics)
        }

    val lines = parsedLyrics.lyrics?.lines
    if (lines.isNullOrEmpty() || lines.all { it.words.isBlank() }) {
        return UnisonSearchResult.NotFound
    }

    val requiresVerification =
        data.confidence.equals("low", ignoreCase = true) ||
            data.matchedBy == "linked_video" ||
            (!matchedByVideoId && data.matchedBy != "isrc")

    val resolvedVideoId = data.videoId.ifBlank { requestedVideoId }
    return UnisonSearchResult.Found(
        lyrics = parsedLyrics,
        videoId = resolvedVideoId,
        submitterDisplayName = data.submitter?.displayName?.takeIf { it.isNotBlank() },
        submitterKeyId = data.submitter?.keyId?.takeIf { it.isNotBlank() },
        requiresVerification = requiresVerification,
    )
}

internal fun rankNetEaseCandidates(
    songs: List<NetEaseSong>,
    expectedTrack: String,
    expectedArtist: String,
    durationSeconds: Int?,
): List<Pair<NetEaseSong, Boolean>> {
    val validDuration = durationSeconds?.takeIf { it > 0 }
    val scored = ArrayList<Triple<NetEaseSong, Boolean, Int>>(songs.size)

    for (song in songs) {
        if (LyricsInstrumentalDetector.isExplicitlyInstrumentalTitle(song.name) ||
            song.name.contains("伴奏") ||
            song.name.contains("纯音乐") ||
            song.name.contains("純音樂")
        ) {
            continue
        }
        val titleOk =
            LyricsMetadataMatcher.titlesMatch(expectedTrack, song.name) ||
                song.alias.any { LyricsMetadataMatcher.titlesMatch(expectedTrack, it) }
        if (!titleOk) continue

        val artistJoined = song.artists.joinToString(", ") { it.name }
        if (expectedArtist.isNotBlank() && artistJoined.isNotBlank() &&
            !LyricsMetadataMatcher.artistsMatch(expectedArtist, artistJoined, expectedTrack)
        ) {
            continue
        }

        val candDurationSec = ((song.duration + 500L) / 1000L).toInt().takeIf { it > 0 }
        val durDiff =
            if (validDuration != null && candDurationSec != null) {
                abs(candDurationSec - validDuration)
            } else {
                null
            }
        if (durDiff != null && durDiff > NETEASE_PLAIN_DURATION_TOLERANCE_SECONDS) {
            continue
        }

        val editionSyncedOk =
            LyricsMetadataMatcher.editionsCompatibleForSync(
                expectedTitle = expectedTrack,
                candidateTitle = song.name,
                candidateAlbum = song.album?.name,
                durationDiffSeconds = durDiff,
            )
        val allowSynced = editionSyncedOk && (durDiff == null || durDiff <= NETEASE_SYNCED_DURATION_TOLERANCE_SECONDS)
        val diffScore = durDiff ?: 0
        scored.add(Triple(song, allowSynced, diffScore))
    }

    return scored
        .sortedWith(
            compareBy<Triple<NetEaseSong, Boolean, Int>>(
                { !it.second },
                { it.third },
            ),
        ).map { it.first to it.second }
}

internal fun parseNetEaseLyricPayload(
    payload: NetEaseLyricResponse,
    allowSynced: Boolean,
): org.simpmusic.lyrics.domain.Lyrics? {
    if (!allowSynced) return null
    val rawYrc = payload.yrc?.lyric?.takeIf { it.isNotBlank() }
    if (rawYrc != null) {
        val parsedYrc = parseNetEaseYrcLyrics(rawYrc)
        if (!parsedYrc.lyrics?.lines.isNullOrEmpty()) {
            return parsedYrc
        }
    }
    val rawLrc = payload.lrc?.lyric?.takeIf { it.isNotBlank() } ?: return null
    val parsedLrc = parseSyncedLyrics(rawLrc)
    if (!parsedLrc.lyrics?.lines.isNullOrEmpty()) {
        return parsedLrc
    }
    val parsedUnsynced = parseUnsyncedLyrics(rawLrc)
    return if (!parsedUnsynced.lyrics?.lines.isNullOrEmpty()) parsedUnsynced else null
}
