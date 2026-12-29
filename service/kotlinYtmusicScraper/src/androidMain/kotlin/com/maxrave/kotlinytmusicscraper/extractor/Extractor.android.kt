package com.maxrave.kotlinytmusicscraper.extractor

import android.os.SystemClock
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.response.DownloadProgress
import com.maxrave.logger.Logger
import dev.maxrave.pipepipe.extractor.NewPipe
import dev.maxrave.pipepipe.extractor.ServiceList
import dev.maxrave.pipepipe.extractor.exceptions.AgeRestrictedContentException as PipeAgeRestrictedContentException
import dev.maxrave.pipepipe.extractor.exceptions.ContentNotAvailableException as PipeContentNotAvailableException
import dev.maxrave.pipepipe.extractor.exceptions.GeographicRestrictionException as PipeGeographicRestrictionException
import dev.maxrave.pipepipe.extractor.exceptions.PaidContentException as PipePaidContentException
import dev.maxrave.pipepipe.extractor.exceptions.PrivateContentException as PipePrivateContentException
import dev.maxrave.pipepipe.extractor.services.youtube.YoutubeApiDecoder
import dev.maxrave.pipepipe.extractor.stream.StreamInfo
import io.ktor.client.engine.ProxyConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.IOException
import okio.Path.Companion.toPath
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import org.schabi.newpipe.extractor.NewPipe as BraveNewPipe
import org.schabi.newpipe.extractor.ServiceList as BraveServiceList
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException as BraveAgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException as BraveContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException as BraveGeographicRestrictionException
import org.schabi.newpipe.extractor.exceptions.PaidContentException as BravePaidContentException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException as BravePrivateContentException
import org.schabi.newpipe.extractor.stream.StreamInfo as BraveStreamInfo

private const val TAG = "Extractor"
private const val LOCAL_TIER = "local"
private const val REMOTE_TIER = "pipepipe.dev"
private const val BRAVE_TIER = "brave"

// How long a PipePipe tier stays skipped after its stream URLs fail HEAD verification.
private const val LOCAL_TIER_SKIP_MS = 10 * 60 * 1000L
private const val REMOTE_TIER_SKIP_MS = 10 * 60 * 1000L
private const val MAX_TIER_SKIP_MS = 30 * 60 * 1000L

// Delay before hedging PipePipe when BravePipe is slow to answer.
private const val HEDGE_PIPE_FALLBACK_MS = 3_500L
private const val PIPE_LOCK_POLL_MS = 50L
private const val PIPE_LOCK_TIMEOUT_MS = 6_000L

private fun Throwable.isPipeTypedPerTrackContentError(): Boolean {
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 8) {
        if (current is PipeContentNotAvailableException ||
            current is PipePrivateContentException ||
            current is PipeAgeRestrictedContentException ||
            current is PipeGeographicRestrictionException ||
            current is PipePaidContentException
        ) {
            return true
        }
        current = current.cause
        depth++
    }
    return false
}

private fun Throwable.isPipeDefinitiveUnavailable(): String? {
    DirectAudioFastPathState.isDefinitiveExtractorUnavailable(this)?.let { return it }
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 8) {
        if (current is PipeContentNotAvailableException ||
            current is PipePrivateContentException ||
            current is PipeAgeRestrictedContentException
        ) {
            val msg = current.message?.trim().orEmpty()
            if (msg.contains("bot", ignoreCase = true) || msg.contains("robô", ignoreCase = true)) {
                return null
            }
            return msg.ifEmpty { current::class.simpleName ?: "Content unavailable" }.take(160)
        }
        current = current.cause
        depth++
    }
    return null
}

private fun Throwable.isBraveTypedPerTrackContentError(): Boolean {
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 8) {
        if (current is BraveContentNotAvailableException ||
            current is BravePrivateContentException ||
            current is BraveAgeRestrictedContentException ||
            current is BraveGeographicRestrictionException ||
            current is BravePaidContentException
        ) {
            return true
        }
        current = current.cause
        depth++
    }
    return false
}

private fun Throwable.isBraveDefinitiveUnavailable(): String? {
    DirectAudioFastPathState.isDefinitiveExtractorUnavailable(this)?.let { return it }
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 8) {
        if (current is BraveContentNotAvailableException ||
            current is BravePrivateContentException ||
            current is BraveAgeRestrictedContentException
        ) {
            val msg = current.message?.trim().orEmpty()
            if (msg.contains("bot", ignoreCase = true) || msg.contains("robô", ignoreCase = true)) {
                return null
            }
            return msg.ifEmpty { current::class.simpleName ?: "Content unavailable" }.take(160)
        }
        current = current.cause
        depth++
    }
    return null
}

actual class Extractor {
    private class TierExtract(
        val streams: List<Pair<Int, String>>,
        val unverifiedTier: String?,
        val servedTier: String,
        val sourceLabel: String,
    )

    private var newPipeDownloader = NewPipeDownloaderImpl(proxy = null)
    private var braveNewPipeDownloader = BraveNewPipeDownloaderImpl(proxy = null)
    private val faradayDecoder = FaradayJsDecoder()
    private val pipePipeLock = ReentrantLock()
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Unified HeadTrustPolicy across local, pipepipe.dev, and brave tiers (HEAD streak +
    // escalating cooldown after a rejection, plus last-served tier attribution for HEAD-verified
    // streams that later return HTTP 403).
    private val tierPolicy = ExtractorTierPolicy(nowMs = { SystemClock.elapsedRealtime() })

    // Set when the local tier's stream URLs are rejected (see pipePipeStreams): until this
    // deadline the local tier is skipped, because retrying it on every track would pay a full
    // local extraction plus a from-scratch solver rebuild and fail the same way again.
    @Volatile
    private var localTierBrokenUntilMs: Long = 0L

    // Set when api.pipepipe.dev's stream URLs also fail HEAD verification, so subsequent fresh
    // tracks go straight to BravePipe instead of wasting ~1.8s per song failing PipePipe first.
    @Volatile
    private var remoteTierBrokenUntilMs: Long = 0L

    @Volatile
    private var localConsecutiveFailures: Int = 0

    @Volatile
    private var remoteConsecutiveFailures: Int = 0

    @Volatile
    private var braveBotCooldownUntilMs: Long = 0L

    private fun markLocalTierBroken() {
        val streak = (++localConsecutiveFailures).coerceAtMost(3)
        val cooldownMs = (LOCAL_TIER_SKIP_MS * (1L shl (streak - 1))).coerceAtMost(MAX_TIER_SKIP_MS)
        localTierBrokenUntilMs = SystemClock.elapsedRealtime() + cooldownMs
    }

    private fun markRemoteTierBroken() {
        val streak = (++remoteConsecutiveFailures).coerceAtMost(3)
        val cooldownMs = (REMOTE_TIER_SKIP_MS * (1L shl (streak - 1))).coerceAtMost(MAX_TIER_SKIP_MS)
        remoteTierBrokenUntilMs = SystemClock.elapsedRealtime() + cooldownMs
    }

    private fun markBraveBotCheck() {
        braveBotCooldownUntilMs =
            maxOf(braveBotCooldownUntilMs, SystemClock.elapsedRealtime() + DirectAudioFastPathState.DEFAULT_BOT_CHECK_COOLDOWN_MS)
        StreamHealthRegistry.markBotCheck()
    }

    private fun localTierSkipped(): Boolean = SystemClock.elapsedRealtime() < localTierBrokenUntilMs

    private fun remoteTierSkipped(): Boolean = SystemClock.elapsedRealtime() < remoteTierBrokenUntilMs

    private fun braveBotSkipped(): Boolean =
        SystemClock.elapsedRealtime() < braveBotCooldownUntilMs || StreamHealthRegistry.isBotCheckActive()

    actual fun init() {
        NewPipe.init(newPipeDownloader)
        BraveNewPipe.init(braveNewPipeDownloader)
        YoutubeApiDecoder.setLocalDecoder(faradayDecoder)
    }

    actual fun setProxy(proxy: ProxyConfig?) {
        newPipeDownloader.updateProxy(proxy)
        braveNewPipeDownloader.updateProxy(proxy)
        updateStreamHealthCheckProxy(proxy)
        faradayDecoder.setProxy(proxy)
    }

    actual fun warmUp() {
        if (!localTierSkipped()) faradayDecoder.warmUp()
    }

    actual fun logIn(cookie: String?) {
        ServiceList.YouTube.tokens = cookie ?: ""
        clearHeadTrust()
    }

    actual fun isStreamUrlReachable(url: String): Boolean = com.maxrave.kotlinytmusicscraper.extractor.isStreamUrlReachable(url)

    actual fun probeStreamUrl(url: String): StreamProbeResult = com.maxrave.kotlinytmusicscraper.extractor.probeStreamUrl(url)

    actual fun cachedSignatureTimestamp(): Int? = faradayDecoder.cachedSignatureTimestamp()

    actual fun currentSignatureTimestamp(): Int? = faradayDecoder.signatureTimestampOrNull()

    actual fun decodeSignatureCiphers(
        signatures: List<String>,
        throttlingParameters: List<String>,
    ): DecodedCipherBatch? = faradayDecoder.decodeBatchOrNull(signatures, throttlingParameters)

    actual fun clearHeadTrust() {
        tierPolicy.reset()
        localTierBrokenUntilMs = 0L
        remoteTierBrokenUntilMs = 0L
        braveBotCooldownUntilMs = 0L
        localConsecutiveFailures = 0
        remoteConsecutiveFailures = 0
    }

    actual fun onStreamRejected(videoId: String) {
        val outcome = tierPolicy.onStreamRejected(videoId, fallbackTier = BRAVE_TIER)
        val rejectedTier = outcome.unverifiedTier
        if (rejectedTier == null) {
            if (outcome.servedTier != null) {
                Logger.w(
                    TAG,
                    "HEAD-verified stream rejected for $videoId on tier=${outcome.servedTier}; resetting HEAD trust streak",
                )
            }
            return
        }
        Logger.w(TAG, "HEAD-skipped stream rejected for $videoId on tier=$rejectedTier; revoking trust")
        if (rejectedTier == LOCAL_TIER) {
            markLocalTierBroken()
            faradayDecoder.invalidateAsync()
        } else if (rejectedTier == REMOTE_TIER) {
            markRemoteTierBroken()
        }
    }

    actual fun onStreamPlaybackConfirmed(videoId: String) {
        tierPolicy.onPlaybackConfirmed(videoId)
    }

    actual fun newPipePlayer(videoId: String): List<Pair<Int, String>> = newPipePlayer(videoId, 0L) { false }

    actual fun newPipePlayer(
        videoId: String,
        isCancelled: () -> Boolean,
    ): List<Pair<Int, String>> = newPipePlayer(videoId, 0L, isCancelled)

    actual fun cancelExtraction(extractionId: Long) {
        ExtractorCallRegistry.cancel(extractionId)
    }

    actual fun newPipePlayer(
        videoId: String,
        extractionId: Long,
        isCancelled: () -> Boolean,
    ): List<Pair<Int, String>> = newPipePlayer(videoId, extractionId, requireVideo = true, isCancelled)

    actual fun newPipePlayer(
        videoId: String,
        extractionId: Long,
        requireVideo: Boolean,
        isCancelled: () -> Boolean,
    ): List<Pair<Int, String>> = newPipePlayer(videoId, extractionId, requireVideo, priorStreamRejected = false, isCancelled = isCancelled)

    actual fun newPipePlayer(
        videoId: String,
        extractionId: Long,
        requireVideo: Boolean,
        priorStreamRejected: Boolean,
        isCancelled: () -> Boolean,
    ): List<Pair<Int, String>> =
        newPipePlayer(videoId, extractionId, requireVideo, priorStreamRejected, fastFailOnHead403 = false, isCancelled = isCancelled)

    actual fun newPipePlayer(
        videoId: String,
        extractionId: Long,
        requireVideo: Boolean,
        priorStreamRejected: Boolean,
        fastFailOnHead403: Boolean,
        isCancelled: () -> Boolean,
    ): List<Pair<Int, String>> =
        newPipePlayer(
            videoId = videoId,
            extractionId = extractionId,
            requireVideo = requireVideo,
            priorStreamRejected = priorStreamRejected,
            fastFailOnHead403 = fastFailOnHead403,
            preferredItag = null,
            preferredAudioLanguage = null,
            cpn = null,
            allowTrackTierSkip = false,
            isCancelled = isCancelled,
        )

    actual fun newPipePlayer(
        videoId: String,
        extractionId: Long,
        requireVideo: Boolean,
        priorStreamRejected: Boolean,
        fastFailOnHead403: Boolean,
        preferredItag: Int?,
        preferredAudioLanguage: String?,
        cpn: String?,
        allowTrackTierSkip: Boolean,
        isCancelled: () -> Boolean,
    ): List<Pair<Int, String>> =
        ExtractorCallRegistry.runWithToken(extractionId, isCancelled) {
            ExtractRefusal.consume(videoId)
            val resultLock = Any()
            var audioOnlyResult: TierExtract? = null
            val collectAudioOnly: (TierExtract) -> Unit = { extract ->
                synchronized(resultLock) {
                    if (audioOnlyResult == null) audioOnlyResult = extract
                }
            }
            val attempts = Collections.synchronizedList(mutableListOf<String>())
            val offlineDetected = AtomicBoolean(!com.maxrave.common.NetworkCoordinator.isOnline)
            val definitiveContentRefusal = AtomicReference<String?>(null)
            val tierSawNonContentFailure = AtomicBoolean(false)
            val headHttp403Count = AtomicInteger(0)
            val shortCircuitedBy403 = AtomicBoolean(false)
            var winner: TierExtract? = null

            try {
                if (isCancelled() || offlineDetected.get()) {
                    if (offlineDetected.get()) recordAttempt(videoId, attempts, "offline:skipped", isCancelled)
                    return@runWithToken emptyList()
                }
                if (tierPolicy.shouldEscalateToDirectFallback(
                        videoId = videoId,
                        allowTrackTierSkip = allowTrackTierSkip,
                        fastFailOnHead403 = fastFailOnHead403,
                    )
                ) {
                    recordAttempt(videoId, attempts, "anon:escalated_to_direct", isCancelled)
                    Logger.d(TAG, "Escalating $videoId directly to authenticated fallback (fastFailOnHead403=$fastFailOnHead403)")
                    return@runWithToken emptyList()
                }

                val localSkipped = localTierSkipped()
                val remoteSkipped = remoteTierSkipped()
                val canSkipRejectedBrave = !localSkipped || !remoteSkipped || allowTrackTierSkip
                val canSkipRejectedRemote = !localSkipped || allowTrackTierSkip || !tierPolicy.wasTierRejectedForTrack(BRAVE_TIER, videoId)
                val canSkipRejectedLocal = !remoteSkipped || allowTrackTierSkip || !tierPolicy.wasTierRejectedForTrack(BRAVE_TIER, videoId)
                val bravePerTrackContentRefusal = AtomicBoolean(false)
                if (localSkipped) {
                    recordAttempt(videoId, attempts, "$LOCAL_TIER:skipped", isCancelled)
                    Logger.d(TAG, "PipePipe[$LOCAL_TIER] skipped for $videoId (stream URLs rejected recently)")
                }
                if (remoteSkipped) {
                    recordAttempt(videoId, attempts, "$REMOTE_TIER:skipped", isCancelled)
                    Logger.d(TAG, "PipePipe[$REMOTE_TIER] skipped for $videoId (stream URLs rejected recently)")
                }

                if (localSkipped && remoteSkipped) {
                    braveStreams(
                        videoId = videoId,
                        attempts = attempts,
                        isCancelled = { offlineDetected.get() || isCancelled() },
                        perTrackContentRefusal = bravePerTrackContentRefusal,
                        definitiveContentRefusal = definitiveContentRefusal,
                        nonContentFailure = tierSawNonContentFailure,
                        offlineDetected = offlineDetected,
                        priorStreamRejected = priorStreamRejected,
                        fastFailOnHead403 = fastFailOnHead403,
                        headHttp403Count = headHttp403Count,
                        shortCircuitedBy403 = shortCircuitedBy403,
                        preferredItag = preferredItag,
                        preferredAudioLanguage = preferredAudioLanguage,
                        cpn = cpn,
                        skipIfTrackRejected = canSkipRejectedBrave,
                    )?.let {
                        winner = it
                        ExtractSource.record(videoId, it.sourceLabel)
                        return@runWithToken it.streams
                    }
                } else {
                    val pipeToken = ExtractorCallRegistry.newChildToken()
                    val braveToken = ExtractorCallRegistry.newChildToken()
                    val raceWon = AtomicBoolean(false)
                    val isPipeCancelled = { raceWon.get() || offlineDetected.get() || shortCircuitedBy403.get() || isCancelled() }
                    val isBraveCancelled = { raceWon.get() || offlineDetected.get() || isCancelled() }
                    val onOfflineAbort: () -> Unit = {
                        if (offlineDetected.compareAndSet(false, true)) {
                            ExtractorCallRegistry.cancel(braveToken)
                            ExtractorCallRegistry.cancel(pipeToken)
                        }
                    }
                    val onDefinitiveRefusalAbort: () -> Unit = {
                        ExtractorCallRegistry.cancel(pipeToken)
                    }

                    ExtractorCallRegistry.registerChild(extractionId, pipeToken)
                    ExtractorCallRegistry.registerChild(extractionId, braveToken)
                    try {
                        val racedWinner =
                            runBlocking(Dispatchers.IO) {
                                racePrimaryWithHedgedFallback(
                                    scope = backgroundScope,
                                    hedgeDelayMs = HEDGE_PIPE_FALLBACK_MS,
                                    isCancelled = { offlineDetected.get() || isCancelled() },
                                    shouldAbortFallback = {
                                        definitiveContentRefusal.get() != null || shortCircuitedBy403.get()
                                    },
                                    runPrimary = {
                                        ExtractorCallRegistry.runWithToken(braveToken, isBraveCancelled) {
                                            braveStreams(
                                                videoId = videoId,
                                                attempts = attempts,
                                                isCancelled = isBraveCancelled,
                                                perTrackContentRefusal = bravePerTrackContentRefusal,
                                                definitiveContentRefusal = definitiveContentRefusal,
                                                nonContentFailure = tierSawNonContentFailure,
                                                offlineDetected = offlineDetected,
                                                onOffline = onOfflineAbort,
                                                onDefinitiveRefusal = onDefinitiveRefusalAbort,
                                                priorStreamRejected = priorStreamRejected,
                                                fastFailOnHead403 = fastFailOnHead403,
                                                headHttp403Count = headHttp403Count,
                                                shortCircuitedBy403 = shortCircuitedBy403,
                                                preferredItag = preferredItag,
                                                preferredAudioLanguage = preferredAudioLanguage,
                                                cpn = cpn,
                                                skipIfTrackRejected = canSkipRejectedBrave,
                                            )
                                        }
                                    },
                                    runFallback = {
                                        ExtractorCallRegistry.runWithToken(pipeToken, isPipeCancelled) {
                                            var fallbackExtract: TierExtract? = null
                                            if (!remoteSkipped && !isPipeCancelled() && definitiveContentRefusal.get() == null) {
                                                fallbackExtract =
                                                    pipePipeStreams(
                                                        videoId = videoId,
                                                        tier = REMOTE_TIER,
                                                        useLocalDecoder = false,
                                                        requireVideo = requireVideo,
                                                        attempts = attempts,
                                                        isCancelled = isPipeCancelled,
                                                        onAudioOnlyResult = collectAudioOnly,
                                                        onOffline = onOfflineAbort,
                                                        definitiveContentRefusal = definitiveContentRefusal,
                                                        nonContentFailure = tierSawNonContentFailure,
                                                        priorStreamRejected = priorStreamRejected,
                                                        fastFailOnHead403 = fastFailOnHead403,
                                                        headHttp403Count = headHttp403Count,
                                                        shortCircuitedBy403 = shortCircuitedBy403,
                                                        preferredItag = preferredItag,
                                                        preferredAudioLanguage = preferredAudioLanguage,
                                                        cpn = cpn,
                                                        skipIfTrackRejected = canSkipRejectedRemote,
                                                    )
                                            }
                                            if (fallbackExtract == null &&
                                                !localSkipped &&
                                                !isPipeCancelled() &&
                                                definitiveContentRefusal.get() == null
                                            ) {
                                                fallbackExtract =
                                                    pipePipeStreams(
                                                        videoId = videoId,
                                                        tier = LOCAL_TIER,
                                                        useLocalDecoder = true,
                                                        requireVideo = requireVideo,
                                                        attempts = attempts,
                                                        isCancelled = isPipeCancelled,
                                                        onAudioOnlyResult = collectAudioOnly,
                                                        onOffline = onOfflineAbort,
                                                        definitiveContentRefusal = definitiveContentRefusal,
                                                        nonContentFailure = tierSawNonContentFailure,
                                                        priorStreamRejected = priorStreamRejected,
                                                        fastFailOnHead403 = fastFailOnHead403,
                                                        headHttp403Count = headHttp403Count,
                                                        shortCircuitedBy403 = shortCircuitedBy403,
                                                        preferredItag = preferredItag,
                                                        preferredAudioLanguage = preferredAudioLanguage,
                                                        cpn = cpn,
                                                        skipIfTrackRejected = canSkipRejectedLocal,
                                                    )
                                            }
                                            fallbackExtract
                                        }
                                    },
                                    onCancelPrimary = {
                                        raceWon.set(true)
                                        ExtractorCallRegistry.cancel(braveToken)
                                    },
                                    onCancelFallback = {
                                        raceWon.set(true)
                                        ExtractorCallRegistry.cancel(pipeToken)
                                    },
                                )
                            }
                        if (racedWinner != null) {
                            winner = racedWinner
                            ExtractSource.record(videoId, racedWinner.sourceLabel)
                            return@runWithToken racedWinner.streams
                        }
                    } finally {
                        raceWon.set(true)
                        ExtractorCallRegistry.unregisterChild(extractionId, pipeToken)
                        ExtractorCallRegistry.unregisterChild(extractionId, braveToken)
                    }
                }

                // Do not hammer tiers in cooldown on every track: allow at most one spaced probe
                // per cooldown tier (>= 60s), and never after a per-track content refusal or 403 short-circuit.
                if (!bravePerTrackContentRefusal.get() &&
                    !shortCircuitedBy403.get() &&
                    definitiveContentRefusal.get() == null &&
                    !offlineDetected.get()
                ) {
                    if (remoteSkipped && !isCancelled() && tierPolicy.canProbeSkippedTier(REMOTE_TIER)) {
                        pipePipeStreams(
                            videoId = videoId,
                            tier = REMOTE_TIER,
                            useLocalDecoder = false,
                            requireVideo = requireVideo,
                            attempts = attempts,
                            isCancelled = { offlineDetected.get() || shortCircuitedBy403.get() || isCancelled() },
                            onAudioOnlyResult = collectAudioOnly,
                            onOffline = { offlineDetected.set(true) },
                            definitiveContentRefusal = definitiveContentRefusal,
                            nonContentFailure = tierSawNonContentFailure,
                            priorStreamRejected = priorStreamRejected,
                            fastFailOnHead403 = fastFailOnHead403,
                            headHttp403Count = headHttp403Count,
                            shortCircuitedBy403 = shortCircuitedBy403,
                            preferredItag = preferredItag,
                            preferredAudioLanguage = preferredAudioLanguage,
                            cpn = cpn,
                            skipIfTrackRejected = canSkipRejectedRemote,
                        )?.let {
                            remoteTierBrokenUntilMs = 0L
                            remoteConsecutiveFailures = 0
                            winner = it
                            ExtractSource.record(videoId, it.sourceLabel)
                            return@runWithToken it.streams
                        }
                    }
                    if (localSkipped && !shortCircuitedBy403.get() && !offlineDetected.get() && !isCancelled() && tierPolicy.canProbeSkippedTier(LOCAL_TIER)) {
                        pipePipeStreams(
                            videoId = videoId,
                            tier = LOCAL_TIER,
                            useLocalDecoder = true,
                            requireVideo = requireVideo,
                            attempts = attempts,
                            isCancelled = { offlineDetected.get() || shortCircuitedBy403.get() || isCancelled() },
                            onAudioOnlyResult = collectAudioOnly,
                            onOffline = { offlineDetected.set(true) },
                            definitiveContentRefusal = definitiveContentRefusal,
                            nonContentFailure = tierSawNonContentFailure,
                            priorStreamRejected = priorStreamRejected,
                            fastFailOnHead403 = fastFailOnHead403,
                            headHttp403Count = headHttp403Count,
                            shortCircuitedBy403 = shortCircuitedBy403,
                            preferredItag = preferredItag,
                            preferredAudioLanguage = preferredAudioLanguage,
                            cpn = cpn,
                            skipIfTrackRejected = canSkipRejectedLocal,
                        )?.let {
                            localTierBrokenUntilMs = 0L
                            localConsecutiveFailures = 0
                            winner = it
                            ExtractSource.record(videoId, it.sourceLabel)
                            return@runWithToken it.streams
                        }
                    }
                }
                if (isCancelled()) return@runWithToken emptyList()
                // No tier produced a complete result; an audio-only one still plays.
                val fallbackAudioOnly = synchronized(resultLock) { audioOnlyResult }
                if (fallbackAudioOnly != null) {
                    winner = fallbackAudioOnly
                    ExtractSource.record(videoId, "PipePipe · audio-only")
                    Logger.d(TAG, "extract source=PipePipe audio-only fallback itags=${fallbackAudioOnly.streams.map { pair -> pair.first }} for $videoId")
                    return@runWithToken fallbackAudioOnly.streams
                }
                val refusal = definitiveContentRefusal.get()
                if (!offlineDetected.get() && refusal != null && !tierSawNonContentFailure.get()) {
                    ExtractRefusal.record(videoId, refusal)
                }
                return@runWithToken emptyList()
            } finally {
                if (!isCancelled()) {
                    val resolved = winner
                    if (resolved != null) {
                        tierPolicy.recordServed(
                            videoId = videoId,
                            tier = resolved.servedTier,
                            unverified = resolved.unverifiedTier != null,
                        )
                    } else {
                        tierPolicy.clearUnverified(videoId)
                    }
                    val snapshot = synchronized(attempts) { attempts.joinToString(" -> ") }
                    ExtractTiming.record(videoId, snapshot)
                }
            }
        }

    actual fun liveHlsUrl(videoId: String): String? {
        if (!com.maxrave.common.NetworkCoordinator.isOnline) return null
        // The same three tiers as newPipePlayer, in the same order and for the same reasons.
        if (!localTierSkipped()) {
            pipePipeLiveHlsUrl(videoId, LOCAL_TIER, useLocalDecoder = true)?.let { return it }
        }
        pipePipeLiveHlsUrl(videoId, REMOTE_TIER, useLocalDecoder = false)?.let { return it }
        return braveLiveHlsUrl(videoId)
    }

    private inline fun <T> withPipePipeLock(
        isCancelled: () -> Boolean,
        block: () -> T,
    ): T? {
        val lockDeadline = SystemClock.elapsedRealtime() + PIPE_LOCK_TIMEOUT_MS
        while (!isCancelled() && SystemClock.elapsedRealtime() < lockDeadline) {
            if (pipePipeLock.tryLock(PIPE_LOCK_POLL_MS, TimeUnit.MILLISECONDS)) {
                return try {
                    block()
                } finally {
                    pipePipeLock.unlock()
                }
            }
        }
        return null
    }

    private fun pipePipeLiveHlsUrl(
        videoId: String,
        tier: String,
        useLocalDecoder: Boolean,
    ): String? =
        runCatching {
            withPipePipeLock({ false }) {
                YoutubeApiDecoder.setLocalDecoder(if (useLocalDecoder) faradayDecoder else null)
                StreamInfo.getInfo(ServiceList.YouTube, "https://music.youtube.com/watch?v=$videoId").hlsUrl
            }
        }.onFailure {
            Logger.w(TAG, "PipePipe[$tier] live extraction failed for $videoId: ${it.message}")
        }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?.also {
                ExtractSource.record(videoId, "PipePipe · $tier · live")
                Logger.d(TAG, "live HLS from PipePipe[$tier] for $videoId")
            }

    private fun braveLiveHlsUrl(videoId: String): String? =
        runCatching {
            BraveStreamInfo.getInfo(BraveServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId").hlsUrl
        }.onFailure {
            Logger.w(TAG, "BravePipe live extraction failed for $videoId: ${it.message}")
        }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?.also {
                ExtractSource.record(videoId, "BravePipe · live")
                Logger.d(TAG, "live HLS from BravePipe for $videoId")
            }

    /**
     * One PipePipe extraction with whatever decoder is requested. Returns null when the
     * attempt produced nothing usable, so the caller moves on to the next tier.
     */
    private fun publishProgress(
        videoId: String,
        attempts: MutableList<String>,
        isCancelled: () -> Boolean,
        activeTier: String? = null,
    ) {
        if (isCancelled()) return
        val snapshot = synchronized(attempts) { ExtractTiming.formatProgress(attempts.toList(), activeTier) }
        if (snapshot.isNotEmpty()) {
            ExtractTiming.record(videoId, snapshot)
        }
    }

    private fun recordAttempt(
        videoId: String,
        attempts: MutableList<String>,
        entry: String,
        isCancelled: () -> Boolean,
    ) {
        attempts.add(entry)
        publishProgress(videoId, attempts, isCancelled)
    }

    private fun pipePipeStreams(
        videoId: String,
        tier: String,
        useLocalDecoder: Boolean,
        requireVideo: Boolean = true,
        attempts: MutableList<String>,
        isCancelled: () -> Boolean = { false },
        onAudioOnlyResult: (TierExtract) -> Unit = {},
        onOffline: () -> Unit = {},
        definitiveContentRefusal: AtomicReference<String?>? = null,
        nonContentFailure: AtomicBoolean? = null,
        priorStreamRejected: Boolean = false,
        fastFailOnHead403: Boolean = false,
        headHttp403Count: AtomicInteger? = null,
        shortCircuitedBy403: AtomicBoolean? = null,
        preferredItag: Int? = null,
        preferredAudioLanguage: String? = null,
        cpn: String? = null,
        skipIfTrackRejected: Boolean = false,
    ): TierExtract? {
        if (skipIfTrackRejected && tierPolicy.wasTierRejectedForTrack(tier, videoId)) {
            recordAttempt(videoId, attempts, "$tier:track_rejected_skip", isCancelled)
            Logger.d(TAG, "PipePipe[$tier] skipped for $videoId (tier already rejected for this track)")
            return null
        }
        val startedAtMs = SystemClock.elapsedRealtime()
        try {
            if (isCancelled()) return null
            publishProgress(videoId, attempts, isCancelled, activeTier = tier)
            val streamInfo =
                withPipePipeLock(isCancelled) {
                    if (isCancelled()) return null
                    YoutubeApiDecoder.setLocalDecoder(if (useLocalDecoder) faradayDecoder else null)
                    StreamInfo.getInfo(ServiceList.YouTube, "https://music.youtube.com/watch?v=$videoId")
                } ?: run {
                    val waitMs = SystemClock.elapsedRealtime() - startedAtMs
                    if (!isCancelled()) {
                        nonContentFailure?.set(true)
                        recordAttempt(videoId, attempts, "$tier:lock_timeout/${waitMs}ms", isCancelled)
                    }
                    return null
                }
            val extractMs = SystemClock.elapsedRealtime() - startedAtMs
            if (isCancelled()) {
                attempts.add("$tier:cancelled/${extractMs}ms")
                return null
            }
            val streamsList = streamInfo.audioStreams + streamInfo.videoStreams + streamInfo.videoOnlyStreams
            val pipeResult =
                streamsList.mapNotNull {
                    (it.itagItem?.id ?: return@mapNotNull null) to it.content
                }
            val complete = if (requireVideo) pipeResult.hasRequiredItags() else pipeResult.hasAudioItag()
            if (!complete && !pipeResult.hasAudioItag()) {
                nonContentFailure?.set(true)
                val got = pipeResult.map { it.first }.distinct().joinToString(",")
                recordAttempt(videoId, attempts, "$tier:noItags($got)/${extractMs}ms", isCancelled)
                Logger.d(TAG, "PipePipe[$tier] missing required itags for $videoId (got=${pipeResult.map { it.first }})")
                if (tier == LOCAL_TIER) {
                    markLocalTierBroken()
                } else if (tier == REMOTE_TIER) {
                    markRemoteTierBroken()
                }
                return null
            }
            val trusted = tierPolicy.canSkipHead(tier, videoId, priorStreamRejected)
            val headDetail: String
            val unverifiedTier: String?
            if (trusted) {
                headDetail = "head=skip"
                unverifiedTier = tier
            } else {
                val headStartedMs = SystemClock.elapsedRealtime()
                val probeResult =
                    pipeResult.probeRandomStream(
                        preferredItag = preferredItag,
                        preferredAudioLanguage = preferredAudioLanguage,
                        cpn = cpn,
                    )
                val headMs = SystemClock.elapsedRealtime() - headStartedMs
                if (isCancelled() || probeResult is StreamProbeResult.Cancelled) {
                    attempts.add("$tier:cancelled/${extractMs}ms")
                    return null
                }
                when (probeResult) {
                    StreamProbeResult.Reachable -> {
                        tierPolicy.onHeadOk(tier)
                        if (tier == LOCAL_TIER) {
                            localConsecutiveFailures = 0
                        } else if (tier == REMOTE_TIER) {
                            remoteConsecutiveFailures = 0
                        }
                        headDetail = "head=${headMs}ms"
                        unverifiedTier = null
                    }
                    is StreamProbeResult.Rejected -> {
                        tierPolicy.onHeadFailed(tier)
                        nonContentFailure?.set(true)
                        val count403 =
                            if (probeResult.httpCode == 403) {
                                headHttp403Count?.incrementAndGet() ?: 1
                            } else {
                                0
                            }
                        if (probeResult.httpCode == 403 &&
                            ExtractorTierPolicy.shouldShortCircuitHead403(priorStreamRejected, count403, fastFailOnHead403)
                        ) {
                            shortCircuitedBy403?.set(true)
                        }
                        recordAttempt(videoId, attempts, "$tier:headHttp${probeResult.httpCode}=${headMs}ms/${extractMs}ms", isCancelled)
                        Logger.d(
                            TAG,
                            "PipePipe[$tier] ${if (complete) "stream" else "audio-only"} URL rejected (HTTP ${probeResult.httpCode}) for $videoId",
                        )
                        // A rejected URL is the one symptom of a stale player table / dead client,
                        // UNLESS another tier or VISIONOS already got HTTP 403 on this same track.
                        val shouldBreak =
                            probeResult.httpCode != 403 ||
                                ExtractorTierPolicy.shouldMarkTierBrokenAfterHead403(priorStreamRejected, count403, fastFailOnHead403)
                        if (shouldBreak) {
                            if (tier == LOCAL_TIER) {
                                markLocalTierBroken()
                                faradayDecoder.invalidateAsync()
                            } else if (tier == REMOTE_TIER) {
                                markRemoteTierBroken()
                            }
                        }
                        return null
                    }
                    is StreamProbeResult.TransportError -> {
                        if (probeResult.isOffline) {
                            recordAttempt(videoId, attempts, "$tier:offline/${extractMs}ms", isCancelled)
                            onOffline()
                            return null
                        }
                        tierPolicy.onHeadFailed(tier)
                        headDetail = "head=timeout_pass(${headMs}ms)"
                        unverifiedTier = tier
                        Logger.d(
                            TAG,
                            "PipePipe[$tier] HEAD probe errored (${probeResult.reason}) for $videoId; allowing unverified stream",
                        )
                    }
                    StreamProbeResult.Cancelled -> return null
                }
            }
            val label = if (tier == LOCAL_TIER) faradayDecoder.lastOutcomeLabel else REMOTE_TIER
            if (!complete) {
                recordAttempt(videoId, attempts, "$tier:audioOnly/${extractMs}ms/$headDetail", isCancelled)
                // Audio with no video at all: playable (the player response's audio formats
                // pair with these URLs), but a complete result from a later tier is better,
                // so this goes to the caller as a fallback and the tiers keep going.
                onAudioOnlyResult(TierExtract(pipeResult, unverifiedTier, tier, "PipePipe · audio-only"))
                return null
            }
            recordAttempt(videoId, attempts, "$tier($label):ok/${extractMs}ms/$headDetail", isCancelled)
            Logger.d(TAG, "extract source=PipePipe[$tier] itags=${pipeResult.map { it.first }} for $videoId")
            return TierExtract(pipeResult, unverifiedTier, tier, "PipePipe · $label")
        } catch (e: Throwable) {
            val extractMs = SystemClock.elapsedRealtime() - startedAtMs
            val isOffline =
                !com.maxrave.common.NetworkCoordinator.isOnline ||
                    DirectAudioFastPathState.isOfflineNetworkError(e)
            if (isOffline) {
                if (DirectAudioFastPathState.isOfflineNetworkError(e)) {
                    com.maxrave.common.NetworkCoordinator.recordOfflineOrDnsError(
                        nowMs = System.currentTimeMillis(),
                        error = e,
                        knownOfficialYouTubeHost = false,
                    )
                }
                recordAttempt(videoId, attempts, "$tier:offline/${extractMs}ms", isCancelled)
                onOffline()
                Logger.d(TAG, "PipePipe[$tier] aborted while offline for $videoId: ${e.message}")
                return null
            }
            if (isCancelled()) {
                attempts.add("$tier:cancelled/${extractMs}ms")
                return null
            }
            val typedContentError = e.isPipeTypedPerTrackContentError()
            val definitiveReason = e.isPipeDefinitiveUnavailable()
            if (definitiveReason != null) {
                val abortableRefusal =
                    DirectAudioFastPathState.isExplicitPrivateOrRemovedReason(definitiveReason) ||
                        DirectAudioFastPathState.isAgeRestricted("LOGIN_REQUIRED", definitiveReason)
                if (abortableRefusal) {
                    definitiveContentRefusal?.compareAndSet(null, definitiveReason)
                }
            } else if (!typedContentError && !DirectAudioFastPathState.isPerTrackContentError(e)) {
                nonContentFailure?.set(true)
            }
            recordAttempt(videoId, attempts, "$tier:err(${e::class.simpleName})/${extractMs}ms", isCancelled)
            Logger.w(TAG, "PipePipe[$tier] extractor failed for $videoId: ${e.message}")
            if (ExtractorTierPolicy.shouldMarkTierBroken(e, isTypedContentUnavailable = typedContentError)) {
                if (tier == LOCAL_TIER) {
                    markLocalTierBroken()
                } else if (tier == REMOTE_TIER) {
                    markRemoteTierBroken()
                }
            }
            return null
        }
    }

    private fun braveStreams(
        videoId: String,
        attempts: MutableList<String>,
        isCancelled: () -> Boolean = { false },
        perTrackContentRefusal: AtomicBoolean? = null,
        definitiveContentRefusal: AtomicReference<String?>? = null,
        nonContentFailure: AtomicBoolean? = null,
        offlineDetected: AtomicBoolean? = null,
        onOffline: () -> Unit = {},
        onDefinitiveRefusal: () -> Unit = {},
        priorStreamRejected: Boolean = false,
        fastFailOnHead403: Boolean = false,
        headHttp403Count: AtomicInteger? = null,
        shortCircuitedBy403: AtomicBoolean? = null,
        preferredItag: Int? = null,
        preferredAudioLanguage: String? = null,
        cpn: String? = null,
        skipIfTrackRejected: Boolean = false,
    ): TierExtract? {
        if (isCancelled()) return null
        if (skipIfTrackRejected && tierPolicy.wasTierRejectedForTrack(BRAVE_TIER, videoId)) {
            recordAttempt(videoId, attempts, "$BRAVE_TIER:track_rejected_skip", isCancelled)
            Logger.d(TAG, "BravePipe skipped for $videoId (tier already rejected for this track)")
            return null
        }
        if (braveBotSkipped()) {
            recordAttempt(videoId, attempts, "$BRAVE_TIER:bot_skipped", isCancelled)
            Logger.d(TAG, "BravePipe skipped for $videoId (active bot-check cooldown)")
            return null
        }
        val startedAtMs = SystemClock.elapsedRealtime()
        publishProgress(videoId, attempts, isCancelled, activeTier = BRAVE_TIER)
        return runCatching {
            val streamInfo =
                BraveStreamInfo.getInfo(BraveServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId")
            val extractMs = SystemClock.elapsedRealtime() - startedAtMs
            if (isCancelled()) {
                attempts.add("$BRAVE_TIER:cancelled/${extractMs}ms")
                return@runCatching null
            }
            val streamsList = streamInfo.audioStreams + streamInfo.videoStreams + streamInfo.videoOnlyStreams
            val braveResult =
                streamsList.mapNotNull {
                    (it.itagItem?.id ?: return@mapNotNull null) to it.content
                }
            if (braveResult.isEmpty() || !braveResult.hasAudioItag()) {
                nonContentFailure?.set(true)
                recordAttempt(videoId, attempts, "$BRAVE_TIER:empty/${extractMs}ms", isCancelled)
                return@runCatching null
            }
            val headDetail: String
            val unverifiedTier: String?
            if (tierPolicy.canSkipHead(BRAVE_TIER, videoId, priorStreamRejected)) {
                headDetail = "head=skip"
                unverifiedTier = BRAVE_TIER
            } else {
                val headStartedMs = SystemClock.elapsedRealtime()
                val probeResult =
                    braveResult.probeRandomStream(
                        preferredItag = preferredItag,
                        preferredAudioLanguage = preferredAudioLanguage,
                        cpn = cpn,
                    )
                val headMs = SystemClock.elapsedRealtime() - headStartedMs
                if (isCancelled() || probeResult is StreamProbeResult.Cancelled) {
                    attempts.add("$BRAVE_TIER:cancelled/${extractMs}ms")
                    return@runCatching null
                }
                when (probeResult) {
                    StreamProbeResult.Reachable -> {
                        tierPolicy.onHeadOk(BRAVE_TIER)
                        headDetail = "head=${headMs}ms"
                        unverifiedTier = null
                    }
                    is StreamProbeResult.Rejected -> {
                        tierPolicy.onHeadFailed(BRAVE_TIER)
                        nonContentFailure?.set(true)
                        if (probeResult.httpCode == 403) {
                            val count403 = headHttp403Count?.incrementAndGet() ?: 1
                            if (ExtractorTierPolicy.shouldShortCircuitHead403(priorStreamRejected, count403, fastFailOnHead403)) {
                                shortCircuitedBy403?.set(true)
                                onDefinitiveRefusal()
                            }
                        }
                        recordAttempt(videoId, attempts, "$BRAVE_TIER:headHttp${probeResult.httpCode}=${headMs}ms/${extractMs}ms", isCancelled)
                        Logger.d(TAG, "BravePipe stream URL rejected (HTTP ${probeResult.httpCode}) for $videoId")
                        return@runCatching null
                    }
                    is StreamProbeResult.TransportError -> {
                        if (probeResult.isOffline) {
                            recordAttempt(videoId, attempts, "$BRAVE_TIER:offline/${extractMs}ms", isCancelled)
                            offlineDetected?.set(true)
                            onOffline()
                            return@runCatching null
                        }
                        tierPolicy.onHeadFailed(BRAVE_TIER)
                        headDetail = "head=timeout_pass(${headMs}ms)"
                        unverifiedTier = BRAVE_TIER
                        Logger.d(
                            TAG,
                            "BravePipe HEAD probe errored (${probeResult.reason}) for $videoId; allowing unverified stream",
                        )
                    }
                    StreamProbeResult.Cancelled -> return@runCatching null
                }
            }
            recordAttempt(videoId, attempts, "$BRAVE_TIER:ok/${extractMs}ms/$headDetail", isCancelled)
            Logger.d(TAG, "extract source=BravePipe itags=${braveResult.map { pair -> pair.first }} for $videoId")
            TierExtract(braveResult, unverifiedTier, BRAVE_TIER, "BravePipe")
        }.onFailure {
            val extractMs = SystemClock.elapsedRealtime() - startedAtMs
            val isOffline =
                !com.maxrave.common.NetworkCoordinator.isOnline ||
                    DirectAudioFastPathState.isOfflineNetworkError(it)
            if (isOffline) {
                if (DirectAudioFastPathState.isOfflineNetworkError(it)) {
                    com.maxrave.common.NetworkCoordinator.recordOfflineOrDnsError(
                        nowMs = System.currentTimeMillis(),
                        error = it,
                        knownOfficialYouTubeHost = true,
                    )
                }
                offlineDetected?.set(true)
                onOffline()
                recordAttempt(videoId, attempts, "$BRAVE_TIER:offline/${extractMs}ms", isCancelled)
                Logger.d(TAG, "BravePipe aborted while offline for $videoId: ${it.message}")
            } else if (isCancelled()) {
                attempts.add("$BRAVE_TIER:cancelled/${extractMs}ms")
            } else if (DirectAudioFastPathState.isBotCheck("LOGIN_REQUIRED", it.message)) {
                markBraveBotCheck()
                nonContentFailure?.set(true)
                recordAttempt(videoId, attempts, "$BRAVE_TIER:bot_cooldown/${extractMs}ms", isCancelled)
                Logger.w(TAG, "BravePipe hit YouTube bot check for $videoId; cooling down for 90s: ${it.message}")
            } else {
                if (DirectAudioFastPathState.isTransientNetworkError(it)) {
                    com.maxrave.common.NetworkCoordinator.recordTransportFailure(System.currentTimeMillis())
                }
                val typedContentError = it.isBraveTypedPerTrackContentError()
                val definitiveReason = it.isBraveDefinitiveUnavailable()
                if (typedContentError || DirectAudioFastPathState.isPerTrackContentError(it)) {
                    perTrackContentRefusal?.set(true)
                } else {
                    nonContentFailure?.set(true)
                }
                if (definitiveReason != null) {
                    val abortableRefusal =
                        DirectAudioFastPathState.isExplicitPrivateOrRemovedReason(definitiveReason) ||
                            DirectAudioFastPathState.isAgeRestricted("LOGIN_REQUIRED", definitiveReason)
                    if (abortableRefusal && definitiveContentRefusal?.compareAndSet(null, definitiveReason) == true) {
                        onDefinitiveRefusal()
                    }
                }
                recordAttempt(videoId, attempts, "$BRAVE_TIER:err(${it::class.simpleName})/${extractMs}ms", isCancelled)
                Logger.w(TAG, "BravePipe extractor failed for $videoId: ${it.message}")
            }
        }.getOrNull()
    }

    actual fun mergeAudioVideoDownload(filePath: String): DownloadProgress {
        val command =
            listOf(
                "-i",
                ("$filePath.mp4"),
                "-i",
                ("$filePath.webm"),
                "-c:v",
                "copy",
                "-c:a",
                "aac",
                "-map",
                "0:v:0",
                "-map",
                "1:a:0",
                "-shortest",
                "$filePath-SimpMusic.mp4",
            ).joinToString(" ")

        if (FileSystem.SYSTEM.exists("$filePath-SimpMusic.mp4".toPath())) {
            FileSystem.SYSTEM.delete("$filePath-SimpMusic.mp4".toPath())
        }

        val session =
            FFmpegKit.execute(
                command,
            )
        if (ReturnCode.isSuccess(session.returnCode)) {
            // SUCCESS
            Logger.d(TAG, "Command succeeded ${session.state}, ${session.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
                FileSystem.SYSTEM.delete("$filePath.mp4".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
            return (DownloadProgress.VIDEO_DONE)
        } else if (ReturnCode.isCancel(session.returnCode)) {
            // CANCEL
            Logger.d(TAG, "Command cancelled ${session.state}, ${session.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
                FileSystem.SYSTEM.delete("$filePath.mp4".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
            return (DownloadProgress.failed(session.failStackTrace ?: "Command cancelled"))
        } else {
            // FAILURE
            Logger.d(TAG, "Command failed ${session.state}, ${session.returnCode}, ${session.failStackTrace}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
                FileSystem.SYSTEM.delete("$filePath.mp4".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
            return (DownloadProgress.failed(session.failStackTrace ?: "FFmpeg command failed"))
        }
    }

    actual fun saveAudioWithThumbnail(
        filePath: String,
        track: SongItem,
    ): DownloadProgress {
        val command =
            listOf(
                "-i",
                ("$filePath.webm"),
                "-q:a 0",
                "$filePath.mp3",
            ).joinToString(" ")

        try {
            if (FileSystem.SYSTEM.exists("$filePath.mp3".toPath())) {
                FileSystem.SYSTEM.delete("$filePath.mp3".toPath())
            }
            if (FileSystem.SYSTEM.exists("$filePath-simpmusic.mp3".toPath())) {
                FileSystem.SYSTEM.delete("$filePath-simpmusic.mp3".toPath())
            }
        } catch (e: IOException) {
            e.printStackTrace()
        }

        val session =
            FFmpegKit.execute(
                command,
            )
        if (ReturnCode.isSuccess(session.returnCode)) {
            // SUCCESS
            Logger.d(TAG, "Command succeeded ${session.state}, ${session.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
        } else if (ReturnCode.isCancel(session.returnCode)) {
            // CANCEL
            Logger.d(TAG, "Command cancelled ${session.state}, ${session.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
            return (DownloadProgress.failed("Error"))
        } else {
            // FAILURE
            Logger.d(TAG, "Command failed ${session.state}, ${session.returnCode}, ${session.failStackTrace}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
            return (DownloadProgress.failed("Error"))
        }

        val commandInject =
            listOf(
                "-i",
                "$filePath.mp3",
                "-i $filePath.jpg",
                "-map 0:a",
                "-map 1:v",
                "-c copy",
                "-id3v2_version 3",
                "-metadata",
                "title=\"${track.title}\"",
                "-metadata",
                "artist=\"${track.artists.joinToString(", ") { it.name }}\"",
                "-metadata",
                "album=\"${track.album?.name ?: track.title}\"",
                "-disposition:v:0 attached_pic",
                "$filePath-simpmusic.mp3",
            ).joinToString(" ")
        val sessionInject =
            FFmpegKit.execute(
                commandInject,
            )
        if (ReturnCode.isSuccess(sessionInject.returnCode)) {
            // SUCCESS
            Logger.d(TAG, "Command succeeded ${sessionInject.state}, ${sessionInject.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.mp3".toPath())
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
            return (DownloadProgress.AUDIO_DONE)
        } else if (ReturnCode.isCancel(sessionInject.returnCode)) {
            // CANCEL
            Logger.d(TAG, "Command cancelled ${sessionInject.state}, ${sessionInject.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
                FileSystem.SYSTEM.delete("$filePath-simpmusic.mp3".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
            return (DownloadProgress.failed("Error"))
        } else {
            // FAILURE
            Logger.d(TAG, "Command failed ${sessionInject.state}, ${sessionInject.returnCode}, ${sessionInject.failStackTrace}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
                FileSystem.SYSTEM.delete("$filePath-simpmusic.mp3".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
            return (DownloadProgress.failed("Error"))
        }
    }
}