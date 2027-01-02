package com.maxrave.domain.lyrics

import com.maxrave.domain.data.model.metadata.Lyrics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Deterministic, cancelable lyrics orchestrator:
 * - Optional cache-first SWR emission for instant display and offline resilience.
 * - Tries preferred provider first with bounded timeout and parallel hedged fallback.
 * - Ranks quality (RICH_SYNCED > LINE_SYNCED > UNSYNCED), upgrading in background without
 *   ever downgrading or overwriting user-authored lyrics.
 * - Distinguishes definitive 404/empty exhaustion from transient network failures.
 */
class LyricsResolver(
    private val readCache: suspend (videoId: String) -> Lyrics?,
    private val fetchSource: suspend (source: LyricsSource, request: LyricsLookupRequest) -> ProviderFetchOutcome,
    private val providerTimeoutMs: Long = DEFAULT_PROVIDER_TIMEOUT_MS,
    private val hedgeDelayMs: Long = DEFAULT_HEDGE_DELAY_MS,
    private val earlyFallbackReleaseMs: Long = DEFAULT_EARLY_FALLBACK_RELEASE_MS,
    private val isOnline: () -> Boolean = { true },
) {
    fun resolve(request: LyricsLookupRequest): Flow<LyricsResolutionEvent> =
        channelFlow {
            var currentBestLyrics: Lyrics? = null
            var currentBestLevel = LyricsQuality.LEVEL_INVALID
            var currentBestOverflow = false
            var currentBestSource: LyricsSource? = null
            var currentFromCache = false
            var cachedSignature: Int? = null
            var simpMusicNotFoundObserved = false
            var anyTransientFailure = false
            var cacheInvalidated = false

            var verifiedBestLyrics: Lyrics? = null
            var letrasJudgeChecked = false
            var ytmOfficialJudgeChecked = false
            var cachedLetrasOutcome: ProviderFetchOutcome? = null
            var cachedYtmOfficialOutcome: ProviderFetchOutcome? = null
            var pendingBlindCandidate: LyricsResolution? = null
            var pendingBlindLevel = LyricsQuality.LEVEL_INVALID
            var pendingBlindOverflow = false
            var onlineAcceptedAny = false
            val finishedSources = HashSet<LyricsSource>(8)

            val trackVariant = LyricsMetadataMatcher.classifyTrackVariant(request.title)
            val titleInstrumental =
                trackVariant == TrackVariantClass.NO_LYRICS_BY_NATURE ||
                    LyricsInstrumentalDetector.isExplicitlyInstrumentalTitle(request.title)
            val isDerivedVariant = trackVariant == TrackVariantClass.DERIVED_ALTERED
            if (request.preferCache) {
                val rawCached = readCache(request.videoId)
                val cachedLevelRaw = LyricsQuality.level(rawCached)
                if (rawCached != null && cachedLevelRaw > LyricsQuality.LEVEL_INVALID) {
                    val signature = LyricsQuality.contentSignature(rawCached)
                    val isUserProtected = signature in request.userProtectedSignatures
                    val cached =
                        if (isUserProtected) {
                            rawCached
                        } else {
                            LyricsHeaderSanitizer.sanitize(
                                lyrics = rawCached,
                                songTitle = request.title,
                                artistName = request.artist,
                            )
                        }
                    val cachedLevel = LyricsQuality.level(cached)
                    if (!isUserProtected && titleInstrumental) {
                        cacheInvalidated = true
                        if (!isOnline() || !request.allowNetwork) {
                            send(
                                LyricsResolutionEvent.Exhausted(
                                    videoId = request.videoId,
                                    definitiveNotFound = false,
                                    confirmedInstrumental = true,
                                    cacheInvalidated = true,
                                ),
                            )
                            return@channelFlow
                        }
                    } else if (cachedLevel > LyricsQuality.LEVEL_INVALID) {
                        val cachedIsUnsynced = cachedLevel == LyricsQuality.LEVEL_UNSYNCED
                        val cachedContradicts =
                            !isUserProtected &&
                                (
                                    LyricsIdentityGuard.contradictsTrack(cached, request.title, request.artist) ||
                                        LyricsContentQualityGuard.hasInvalidOrMismatchedSyncedTiming(cached, request.durationSeconds) ||
                                        (isDerivedVariant && cachedIsUnsynced)
                                )
                        val holdVariantCacheForRevalidation =
                            !isUserProtected && isDerivedVariant && request.revalidateStaleCache
                        if (cachedContradicts || holdVariantCacheForRevalidation) {
                            cacheInvalidated = true
                        } else {
                            val cachedOverflow = LyricsQuality.hasSyncedTimestampOverflow(cached, request.durationSeconds)
                            cachedSignature = signature
                            currentBestLyrics = cached
                            currentBestLevel = cachedLevel
                            currentBestOverflow = cachedOverflow
                            currentBestSource = LyricsSource.OFFLINE
                            currentFromCache = true
                            val cacheWasSanitized =
                                !isUserProtected && cached.lines?.size != rawCached.lines?.size
                            send(
                                LyricsResolutionEvent.Found(
                                    LyricsResolution(
                                        videoId = request.videoId,
                                        lyrics = cached,
                                        source = LyricsSource.OFFLINE,
                                        fromCache = true,
                                        isUserProtected = isUserProtected,
                                        cacheSanitized = cacheWasSanitized,
                                    ),
                                ),
                            )
                            if (isUserProtected ||
                                (!cachedOverflow && !request.revalidateStaleCache && (cachedLevel >= LyricsQuality.LEVEL_RICH_SYNCED || !request.allowUpgradeScan))
                            ) {
                                return@channelFlow
                            }
                        }
                    }
                }
            }
            if (titleInstrumental) {
                // Only allow exact videoId-backed lookup when online; never perform text search.
                if (!isOnline() || !request.allowNetwork) {
                    send(
                        LyricsResolutionEvent.Exhausted(
                            videoId = request.videoId,
                            definitiveNotFound = false,
                            confirmedInstrumental = true,
                            cacheInvalidated = cacheInvalidated,
                        ),
                    )
                    return@channelFlow
                }
                send(
                    LyricsResolutionEvent.Exhausted(
                        videoId = request.videoId,
                        definitiveNotFound = true,
                        confirmedInstrumental = true,
                        cacheInvalidated = cacheInvalidated,
                    ),
                )
                return@channelFlow
            }
            if (!isOnline() || !request.allowNetwork) {
                if (currentBestLyrics == null) {
                    send(
                        LyricsResolutionEvent.Exhausted(
                            videoId = request.videoId,
                            definitiveNotFound = false,
                            cacheInvalidated = cacheInvalidated,
                        ),
                    )
                }
                return@channelFlow
            }
            if (request.networkFetchDelayMs > 0L) {
                delay(request.networkFetchDelayMs)
            }

            val sources = orderedSources(request.preferredSource, request.allowSpotify, request.preferYtmOfficialFirst)
            if (sources.isEmpty()) {
                if (currentBestLyrics == null) {
                    send(LyricsResolutionEvent.Exhausted(request.videoId, definitiveNotFound = true, cacheInvalidated = cacheInvalidated))
                }
                return@channelFlow
            }

            val verificationSources = sources.filter { it.isCatalogVerified() }.toSet()

            fun hasPendingVerificationSource(): Boolean = verificationSources.any { it !in finishedSources }

            fun canAcceptBlindCandidate(candidate: Lyrics): Boolean {
                val verified = verifiedBestLyrics
                if (verified == null) {
                    // Never blindly accept unverified/blind providers (e.g. BetterLyrics) on derived
                    // variants (Remix, Slowed, Nightcore, Mashup) when no verified source confirmed it.
                    return !isDerivedVariant
                }
                return LyricsIdentityGuard.checkTextualConsensus(verified, candidate) != TextualConsensus.CONFLICT
            }

            suspend fun emitCandidate(
                resolution: LyricsResolution,
                level: Int,
                overflow: Boolean,
                isFromCache: Boolean = false,
            ) {
                val cleanedResolution =
                    if (!isFromCache && !resolution.source.isCatalogVerified() && verifiedBestLyrics != null) {
                        val stripped =
                            LyricsHeaderSanitizer.stripLeadingNonSungLinesAgainstReference(
                                candidate = resolution.lyrics,
                                reference = verifiedBestLyrics,
                            )
                        if (stripped !== resolution.lyrics) resolution.copy(lyrics = stripped) else resolution
                    } else {
                        resolution
                    }
                if (!isFromCache) onlineAcceptedAny = true
                currentBestLyrics = cleanedResolution.lyrics
                currentBestLevel = level
                currentBestOverflow = overflow
                currentBestSource = cleanedResolution.source
                currentFromCache = isFromCache
                send(LyricsResolutionEvent.Found(cleanedResolution))
            }

            suspend fun ensureFallbackJudgesChecked() {
                if (!ytmOfficialJudgeChecked) {
                    ytmOfficialJudgeChecked = true
                    if (LyricsSource.YTM_OFFICIAL !in finishedSources) {
                        val ytmOutcome =
                            try {
                                withTimeoutOrNull(providerTimeoutMs) {
                                    fetchSource(LyricsSource.YTM_OFFICIAL, request)
                                } ?: ProviderFetchOutcome.TransientFailure("Timeout after ${providerTimeoutMs}ms")
                            } catch (e: CancellationException) {
                                throw e
                            } catch (t: Throwable) {
                                ProviderFetchOutcome.TransientFailure(t.message)
                            }
                        cachedYtmOfficialOutcome = ytmOutcome
                        finishedSources.add(LyricsSource.YTM_OFFICIAL)
                        if (ytmOutcome is ProviderFetchOutcome.Success &&
                            LyricsQuality.level(ytmOutcome.lyrics) > LyricsQuality.LEVEL_INVALID &&
                            !LyricsIdentityGuard.contradictsTrack(ytmOutcome.lyrics, request.title, request.artist) &&
                            verifiedBestLyrics == null
                        ) {
                            verifiedBestLyrics = ytmOutcome.lyrics
                        }
                    }
                }
                if (verifiedBestLyrics == null && !letrasJudgeChecked) {
                    letrasJudgeChecked = true
                    if (LyricsSource.LETRAS !in finishedSources) {
                        val outcome =
                            try {
                                withTimeoutOrNull(providerTimeoutMs) {
                                    fetchSource(LyricsSource.LETRAS, request)
                                } ?: ProviderFetchOutcome.TransientFailure("Timeout after ${providerTimeoutMs}ms")
                            } catch (e: CancellationException) {
                                throw e
                            } catch (t: Throwable) {
                                ProviderFetchOutcome.TransientFailure(t.message)
                            }
                        cachedLetrasOutcome = outcome
                        finishedSources.add(LyricsSource.LETRAS)
                        if (outcome is ProviderFetchOutcome.Success &&
                            LyricsQuality.level(outcome.lyrics) > LyricsQuality.LEVEL_INVALID &&
                            !LyricsIdentityGuard.contradictsTrack(outcome.lyrics, request.title, request.artist) &&
                            verifiedBestLyrics == null
                        ) {
                            verifiedBestLyrics = outcome.lyrics
                        }
                    }
                }
            }

            fun bestFallbackJudgeResolution(): Pair<LyricsSource, Lyrics>? {
                if (isDerivedVariant) return null
                val ytmOutcome = cachedYtmOfficialOutcome
                if (ytmOutcome is ProviderFetchOutcome.Success &&
                    LyricsQuality.level(ytmOutcome.lyrics) > LyricsQuality.LEVEL_INVALID &&
                    !LyricsIdentityGuard.contradictsTrack(ytmOutcome.lyrics, request.title, request.artist)
                ) {
                    return LyricsSource.YTM_OFFICIAL to ytmOutcome.lyrics
                }
                val letrasOutcome = cachedLetrasOutcome
                if (letrasOutcome is ProviderFetchOutcome.Success &&
                    LyricsQuality.level(letrasOutcome.lyrics) > LyricsQuality.LEVEL_INVALID &&
                    !LyricsIdentityGuard.contradictsTrack(letrasOutcome.lyrics, request.title, request.artist)
                ) {
                    return LyricsSource.LETRAS to letrasOutcome.lyrics
                }
                return null
            }

            var pendingUnsyncedCandidate: LyricsResolution? = null
            var pendingUnsyncedFromVerified = false

            fun hasPendingSyncedSource(): Boolean =
                sources.any { candidateSource ->
                    candidateSource != LyricsSource.YTM_OFFICIAL &&
                        candidateSource != LyricsSource.YOUTUBE &&
                        candidateSource !in finishedSources
                }

            fun recordPendingUnsynced(
                resolution: LyricsResolution,
                fromVerified: Boolean,
            ) {
                if (pendingUnsyncedCandidate == null ||
                    (fromVerified && !pendingUnsyncedFromVerified) ||
                    resolution.source == LyricsSource.YTM_OFFICIAL
                ) {
                    pendingUnsyncedCandidate = resolution
                    pendingUnsyncedFromVerified = fromVerified
                }
            }

            suspend fun tryFlushPendingBlindCandidate() {
                val pending = pendingBlindCandidate ?: return
                if (verifiedBestLyrics == null && hasPendingVerificationSource()) return
                if (verifiedBestLyrics == null && (!ytmOfficialJudgeChecked || !letrasJudgeChecked)) {
                    ensureFallbackJudgesChecked()
                }
                if (!canAcceptBlindCandidate(pending.lyrics)) {
                    pendingBlindCandidate = null
                    pendingBlindLevel = LyricsQuality.LEVEL_INVALID
                    pendingBlindOverflow = false
                    val fallbackPair = bestFallbackJudgeResolution()
                    if (fallbackPair != null) {
                        val (judgeSource, judgeLyrics) = fallbackPair
                        val activeSource = currentBestSource
                        val currentConflicts =
                            currentBestLyrics != null &&
                                activeSource != null &&
                                !activeSource.isCatalogVerified() &&
                                LyricsIdentityGuard.checkTextualConsensus(judgeLyrics, currentBestLyrics) == TextualConsensus.CONFLICT
                        if (currentBestLyrics == null || currentConflicts || (currentFromCache && request.revalidateStaleCache && !onlineAcceptedAny)) {
                            emitCandidate(
                                resolution =
                                    LyricsResolution(
                                        videoId = request.videoId,
                                        lyrics = judgeLyrics,
                                        source = judgeSource,
                                        fromCache = false,
                                        simpMusicNotFoundObserved = simpMusicNotFoundObserved,
                                    ),
                                level = LyricsQuality.level(judgeLyrics),
                                overflow = false,
                            )
                        }
                    }
                    return
                }

                if (pendingBlindLevel == LyricsQuality.LEVEL_UNSYNCED && hasPendingSyncedSource()) {
                    recordPendingUnsynced(
                        resolution = pending.copy(simpMusicNotFoundObserved = simpMusicNotFoundObserved),
                        fromVerified = pending.source.isCatalogVerified(),
                    )
                    pendingBlindCandidate = null
                    pendingBlindLevel = LyricsQuality.LEVEL_INVALID
                    pendingBlindOverflow = false
                    return
                }

                val isStaleMigrationReplace = currentFromCache && request.revalidateStaleCache && !onlineAcceptedAny
                val isBetterThanCurrent =
                    isStaleMigrationReplace ||
                        pendingBlindLevel > currentBestLevel ||
                        (currentBestLyrics != null && pendingBlindLevel == currentBestLevel && currentBestOverflow && !pendingBlindOverflow) ||
                        currentBestLyrics == null
                if (isBetterThanCurrent) {
                    emitCandidate(
                        resolution = pending.copy(simpMusicNotFoundObserved = simpMusicNotFoundObserved),
                        level = pendingBlindLevel,
                        overflow = pendingBlindOverflow,
                    )
                }
                pendingBlindCandidate = null
                pendingBlindLevel = LyricsQuality.LEVEL_INVALID
                pendingBlindOverflow = false
            }

            var earlyFallbackReleased = false
            val earlyReleaseChannel = Channel<Unit>(Channel.CONFLATED)

            suspend fun tryFlushEarlyHeldFallback() {
                if (!earlyFallbackReleased || currentBestLyrics != null) return
                val heldUnsynced = pendingUnsyncedCandidate
                if (heldUnsynced != null && pendingUnsyncedFromVerified) {
                    pendingUnsyncedCandidate = null
                    pendingUnsyncedFromVerified = false
                    emitCandidate(
                        resolution = heldUnsynced.copy(simpMusicNotFoundObserved = simpMusicNotFoundObserved),
                        level = LyricsQuality.level(heldUnsynced.lyrics),
                        overflow = false,
                    )
                    return
                }
                val fallbackPair = bestFallbackJudgeResolution()
                if (fallbackPair != null) {
                    val (judgeSource, judgeLyrics) = fallbackPair
                    emitCandidate(
                        resolution =
                            LyricsResolution(
                                videoId = request.videoId,
                                lyrics = judgeLyrics,
                                source = judgeSource,
                                fromCache = false,
                                simpMusicNotFoundObserved = simpMusicNotFoundObserved,
                            ),
                        level = LyricsQuality.level(judgeLyrics),
                        overflow = false,
                    )
                }
            }

            val primary = sources.first()
            val others = sources.drop(1)
            val completionChannel = Channel<Pair<LyricsSource, ProviderFetchOutcome>>(sources.size)
            val launchMutex = Mutex()
            val launchedOtherJobs = ArrayList<Job>(others.size)
            var othersLaunched = false
            var pendingCount = 1

            fun launchSource(source: LyricsSource): Job =
                launch(start = CoroutineStart.DEFAULT) {
                    val outcome =
                        try {
                            withTimeoutOrNull(providerTimeoutMs) {
                                fetchSource(source, request)
                            } ?: ProviderFetchOutcome.TransientFailure("Timeout after ${providerTimeoutMs}ms")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            ProviderFetchOutcome.TransientFailure(t.message)
                        }
                    completionChannel.trySend(source to outcome)
                }

            suspend fun ensureOthersLaunched() {
                launchMutex.withLock {
                    if (othersLaunched || others.isEmpty()) return
                    othersLaunched = true
                    pendingCount += others.size
                    others.forEach { fallbackSource ->
                        launchedOtherJobs.add(launchSource(fallbackSource))
                    }
                }
            }

            val primaryJob = launchSource(primary)
            val hedgeJob =
                if (others.isNotEmpty()) {
                    launch {
                        delay(hedgeDelayMs)
                        ensureOthersLaunched()
                    }
                } else {
                    null
                }
            val earlyReleaseJob =
                if (earlyFallbackReleaseMs > 0L) {
                    launch {
                        delay(earlyFallbackReleaseMs)
                        earlyReleaseChannel.trySend(Unit)
                    }
                } else {
                    null
                }

            var handled = 0
            while (true) {
                val expected = launchMutex.withLock { pendingCount }
                if (handled >= expected) break
                val event =
                    select<Pair<LyricsSource, ProviderFetchOutcome>?> {
                        completionChannel.onReceive { it }
                        if (!earlyFallbackReleased) {
                            earlyReleaseChannel.onReceive { null }
                        }
                    }
                if (event == null) {
                    earlyFallbackReleased = true
                    tryFlushEarlyHeldFallback()
                    continue
                }
                val (source, outcome) = event
                handled++
                finishedSources.add(source)
                if (source == LyricsSource.YTM_OFFICIAL) {
                    ytmOfficialJudgeChecked = true
                    cachedYtmOfficialOutcome = outcome
                } else if (source == LyricsSource.LETRAS) {
                    letrasJudgeChecked = true
                    cachedLetrasOutcome = outcome
                }

                when (outcome) {
                    is ProviderFetchOutcome.ConfirmedInstrumental -> {
                        earlyReleaseJob?.cancel()
                        hedgeJob?.cancel()
                        primaryJob.cancel()
                        launchedOtherJobs.forEach { it.cancel() }
                        send(
                            LyricsResolutionEvent.Exhausted(
                                videoId = request.videoId,
                                definitiveNotFound = true,
                                confirmedInstrumental = true,
                            ),
                        )
                        return@channelFlow
                    }
                    is ProviderFetchOutcome.DefinitiveNotFound -> {
                        if (source == LyricsSource.SIMPMUSIC) {
                            simpMusicNotFoundObserved = true
                        }
                    }
                    is ProviderFetchOutcome.TransientFailure -> {
                        anyTransientFailure = true
                    }
                    is ProviderFetchOutcome.Success -> {
                        val candidateLevel = LyricsQuality.level(outcome.lyrics)
                        val contradicts =
                            LyricsIdentityGuard.contradictsTrack(
                                lyrics = outcome.lyrics,
                                expectedTitle = request.title,
                                expectedArtist = request.artist,
                            )
                        val brokenTiming =
                            LyricsContentQualityGuard.hasInvalidOrMismatchedSyncedTiming(
                                lyrics = outcome.lyrics,
                                durationSeconds = request.durationSeconds,
                            )
                        val truncatedAgainstVerified =
                            verifiedBestLyrics != null &&
                                LyricsContentQualityGuard.isSignificantlyTruncatedAgainstReference(
                                    candidate = outcome.lyrics,
                                    reference = verifiedBestLyrics,
                                )
                        val needsConsensus = source.isBlindMetadataSource() || outcome.requiresVerification
                        val conflictsWithVerified =
                            !source.isCatalogVerified() &&
                                !needsConsensus &&
                                verifiedBestLyrics != null &&
                                LyricsIdentityGuard.checkTextualConsensus(verifiedBestLyrics, outcome.lyrics) == TextualConsensus.CONFLICT
                        val derivedVariantStaticBlocked =
                            isDerivedVariant &&
                                (
                                    source == LyricsSource.YTM_OFFICIAL ||
                                        (candidateLevel == LyricsQuality.LEVEL_UNSYNCED &&
                                            (source == LyricsSource.LETRAS || source == LyricsSource.YOUTUBE))
                                )
                        if (candidateLevel > LyricsQuality.LEVEL_INVALID &&
                            !contradicts &&
                            !brokenTiming &&
                            !conflictsWithVerified &&
                            !truncatedAgainstVerified &&
                            !derivedVariantStaticBlocked
                        ) {
                            val candidateOverflow =
                                LyricsQuality.hasSyncedTimestampOverflow(outcome.lyrics, request.durationSeconds)
                            val candidatePossiblyTruncated =
                                LyricsContentQualityGuard.isSyncedEndingPossiblyTruncated(outcome.lyrics, request.durationSeconds)
                            if (source.isCatalogVerified() &&
                                (verifiedBestLyrics == null ||
                                    LyricsContentQualityGuard.countSubstantiveLines(outcome.lyrics) >
                                    LyricsContentQualityGuard.countSubstantiveLines(verifiedBestLyrics))
                            ) {
                                verifiedBestLyrics = outcome.lyrics
                            }

                            if (needsConsensus &&
                                verifiedBestLyrics == null &&
                                (hasPendingVerificationSource() || !ytmOfficialJudgeChecked || !letrasJudgeChecked)
                            ) {
                                // Defer blind/unverified provider emission until catalog-verified sources
                                // (or YTM_OFFICIAL / Letras judges) confirm the lyrics belong to the same song.
                                val shouldHold =
                                    pendingBlindCandidate == null ||
                                        candidateLevel > pendingBlindLevel ||
                                        (candidateLevel == pendingBlindLevel && pendingBlindOverflow && !candidateOverflow)
                                if (shouldHold) {
                                    pendingBlindCandidate =
                                        LyricsResolution(
                                            videoId = request.videoId,
                                            lyrics = outcome.lyrics,
                                            source = source,
                                            fromCache = false,
                                            youtubeTranslatedLyrics = outcome.translatedLyrics,
                                            simpMusicNotFoundObserved = simpMusicNotFoundObserved,
                                            attribution = outcome.attribution,
                                        )
                                    pendingBlindLevel = candidateLevel
                                    pendingBlindOverflow = candidateOverflow
                                }
                            } else if (!needsConsensus || canAcceptBlindCandidate(outcome.lyrics)) {
                                if (candidateLevel == LyricsQuality.LEVEL_UNSYNCED && hasPendingSyncedSource()) {
                                    recordPendingUnsynced(
                                        resolution =
                                            LyricsResolution(
                                                videoId = request.videoId,
                                                lyrics = outcome.lyrics,
                                                source = source,
                                                fromCache = false,
                                                youtubeTranslatedLyrics = outcome.translatedLyrics,
                                                simpMusicNotFoundObserved = simpMusicNotFoundObserved,
                                                attribution = outcome.attribution,
                                            ),
                                        fromVerified = source.isCatalogVerified(),
                                    )
                                } else {
                                    val signature = LyricsQuality.contentSignature(outcome.lyrics)
                                    val currentTruncatedByCandidate =
                                        currentBestLyrics != null &&
                                            source.isCatalogVerified() &&
                                            LyricsContentQualityGuard.isSignificantlyTruncatedAgainstReference(
                                                candidate = currentBestLyrics,
                                                reference = outcome.lyrics,
                                            )
                                    val currentSuspectTimingFixed =
                                        currentBestLyrics != null &&
                                            candidateLevel == currentBestLevel &&
                                            !candidateOverflow &&
                                            !candidatePossiblyTruncated &&
                                            LyricsContentQualityGuard.isSyncedEndingPossiblyTruncated(
                                                currentBestLyrics,
                                                request.durationSeconds,
                                            )
                                    val isStaleMigrationReplace =
                                        currentFromCache &&
                                            request.revalidateStaleCache &&
                                            !onlineAcceptedAny &&
                                            (!candidateOverflow || currentBestOverflow)
                                    val isSameTierCacheRefresh =
                                        currentFromCache &&
                                            source == request.preferredSource &&
                                            candidateLevel == currentBestLevel &&
                                            signature != cachedSignature &&
                                            (!candidateOverflow || currentBestOverflow)
                                    val isTimingFix =
                                        currentBestLyrics != null &&
                                            candidateLevel == currentBestLevel &&
                                            currentBestOverflow &&
                                            !candidateOverflow
                                    val isUpgrade = candidateLevel > currentBestLevel
                                    val activeSource = currentBestSource
                                    val isIdentityCorrection =
                                        source.isCatalogVerified() &&
                                            currentBestLyrics != null &&
                                            activeSource != null &&
                                            !activeSource.isCatalogVerified() &&
                                            LyricsIdentityGuard.checkTextualConsensus(outcome.lyrics, currentBestLyrics) == TextualConsensus.CONFLICT
                                    if (isUpgrade ||
                                        isTimingFix ||
                                        isSameTierCacheRefresh ||
                                        isIdentityCorrection ||
                                        isStaleMigrationReplace ||
                                        currentTruncatedByCandidate ||
                                        currentSuspectTimingFixed
                                    ) {
                                        emitCandidate(
                                            resolution =
                                                LyricsResolution(
                                                    videoId = request.videoId,
                                                    lyrics = outcome.lyrics,
                                                    source = source,
                                                    fromCache = false,
                                                    youtubeTranslatedLyrics = outcome.translatedLyrics,
                                                    simpMusicNotFoundObserved = simpMusicNotFoundObserved,
                                                    attribution = outcome.attribution,
                                                ),
                                            level = candidateLevel,
                                            overflow = candidateOverflow,
                                        )
                                    }
                                }
                            }
                        } else {
                            // Unusable, broken-timed, or contradictory payload treated as missing so fallback continues cleanly.
                            if (source == LyricsSource.SIMPMUSIC) simpMusicNotFoundObserved = true
                        }
                    }
                }

                tryFlushPendingBlindCandidate()
                tryFlushEarlyHeldFallback()

                val currentPossiblyTruncated =
                    LyricsContentQualityGuard.isSyncedEndingPossiblyTruncated(
                        lyrics = currentBestLyrics,
                        durationSeconds = request.durationSeconds,
                    )
                if (currentBestLevel >= LyricsQuality.LEVEL_RICH_SYNCED &&
                    !currentBestOverflow &&
                    !currentPossiblyTruncated &&
                    (!currentFromCache || !request.revalidateStaleCache || onlineAcceptedAny)
                ) {
                    earlyReleaseJob?.cancel()
                    hedgeJob?.cancel()
                    primaryJob.cancel()
                    launchedOtherJobs.forEach { it.cancel() }
                    break
                }

                // If primary finished (with not-found, < RICH_SYNCED, or overflowing/possibly-truncated timestamps),
                // or a blind/unverified candidate needs verification, or we have no synced lyrics yet: launch others immediately.
                if (source == primary ||
                    currentBestLyrics == null ||
                    pendingBlindCandidate != null ||
                    pendingUnsyncedCandidate != null ||
                    currentPossiblyTruncated ||
                    (currentFromCache && request.revalidateStaleCache && !onlineAcceptedAny)
                ) {
                    val allowMoreSources =
                        currentBestLyrics == null ||
                            request.allowUpgradeScan ||
                            request.revalidateStaleCache ||
                            currentBestOverflow ||
                            currentPossiblyTruncated ||
                            (pendingBlindCandidate != null && hasPendingVerificationSource()) ||
                            (pendingUnsyncedCandidate != null && hasPendingSyncedSource())
                    if (allowMoreSources) {
                        hedgeJob?.cancel()
                        ensureOthersLaunched()
                    } else if (source == primary) {
                        earlyReleaseJob?.cancel()
                        hedgeJob?.cancel()
                        launchedOtherJobs.forEach { it.cancel() }
                        break
                    }
                }
            }

            earlyReleaseJob?.cancel()
            tryFlushPendingBlindCandidate()

            // Official static lyrics fallback (YouTube Music Musixmatch/LyricFind -> held online UNSYNCED -> Letras.mus.br):
            // queried/flushed only when no online synced provider matched cleanly (or when active lyrics appear truncated
            // compared to an official complete sheet).
            val activeBest = currentBestLyrics
            val activeLooksSuspect =
                activeBest == null ||
                    (currentFromCache && request.revalidateStaleCache && !onlineAcceptedAny) ||
                    LyricsContentQualityGuard.isSyncedEndingPossiblyTruncated(activeBest, request.durationSeconds)
            if (activeLooksSuspect) {
                if (!ytmOfficialJudgeChecked || !letrasJudgeChecked) {
                    ensureFallbackJudgesChecked()
                }
                val fallbackPair = bestFallbackJudgeResolution()
                val activeTruncatedAgainstFallback =
                    activeBest != null &&
                        fallbackPair != null &&
                        LyricsContentQualityGuard.isSignificantlyTruncatedAgainstReference(
                            candidate = activeBest,
                            reference = fallbackPair.second,
                        )
                if (fallbackPair != null && (activeBest == null || (currentFromCache && request.revalidateStaleCache && !onlineAcceptedAny) || activeTruncatedAgainstFallback)) {
                    val (judgeSource, judgeLyrics) = fallbackPair
                    emitCandidate(
                        resolution =
                            LyricsResolution(
                                videoId = request.videoId,
                                lyrics = judgeLyrics,
                                source = judgeSource,
                                fromCache = false,
                                simpMusicNotFoundObserved = simpMusicNotFoundObserved,
                            ),
                        level = LyricsQuality.level(judgeLyrics),
                        overflow = false,
                    )
                } else if (activeBest == null || (currentFromCache && request.revalidateStaleCache && !onlineAcceptedAny)) {
                    val heldUnsynced = pendingUnsyncedCandidate
                    if (heldUnsynced != null) {
                        emitCandidate(
                            resolution = heldUnsynced.copy(simpMusicNotFoundObserved = simpMusicNotFoundObserved),
                            level = LyricsQuality.level(heldUnsynced.lyrics),
                            overflow = false,
                        )
                    }
                }
            }

            if (currentBestLyrics == null) {
                send(
                    LyricsResolutionEvent.Exhausted(
                        videoId = request.videoId,
                        definitiveNotFound = !anyTransientFailure,
                        cacheInvalidated = cacheInvalidated,
                    ),
                )
            }
        }

    companion object {
        const val DEFAULT_PROVIDER_TIMEOUT_MS = 4_500L
        const val DEFAULT_HEDGE_DELAY_MS = 900L
        const val DEFAULT_EARLY_FALLBACK_RELEASE_MS = 2_500L

        fun orderedSources(
            preferred: LyricsSource,
            allowSpotify: Boolean,
            preferYtmOfficialFirst: Boolean = false,
        ): List<LyricsSource> {
            val baseOrder =
                listOf(
                    LyricsSource.LRCLIB,
                    LyricsSource.PAXSENIX,
                    LyricsSource.UNISON,
                    LyricsSource.NETEASE,
                    LyricsSource.SPOTIFY,
                    LyricsSource.BETTER_LYRICS,
                    LyricsSource.SIMPMUSIC,
                    LyricsSource.YTM_OFFICIAL,
                    LyricsSource.YOUTUBE,
                )
            return buildList {
                if (preferYtmOfficialFirst && preferred == LyricsSource.LRCLIB) {
                    add(LyricsSource.YTM_OFFICIAL)
                } else if (preferred != LyricsSource.OFFLINE &&
                    preferred != LyricsSource.LETRAS &&
                    (preferred != LyricsSource.SPOTIFY || allowSpotify)
                ) {
                    add(preferred)
                }
                for (source in baseOrder) {
                    if (source !in this && (source != LyricsSource.SPOTIFY || allowSpotify)) {
                        add(source)
                    }
                }
            }
        }
    }
}
