package com.maxrave.kotlinytmusicscraper.extractor

import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.response.DownloadProgress
import io.ktor.client.engine.ProxyConfig

expect class Extractor() {
    fun init()

    fun setProxy(proxy: ProxyConfig?)

    fun logIn(cookie: String?)

    fun mergeAudioVideoDownload(filePath: String): DownloadProgress

    fun saveAudioWithThumbnail(
        filePath: String,
        track: SongItem,
    ): DownloadProgress

    fun newPipePlayer(videoId: String): List<Pair<Int, String>>

    fun newPipePlayer(
        videoId: String,
        isCancelled: () -> Boolean,
    ): List<Pair<Int, String>>

    fun newPipePlayer(
        videoId: String,
        extractionId: Long,
        isCancelled: () -> Boolean,
    ): List<Pair<Int, String>>

    fun newPipePlayer(
        videoId: String,
        extractionId: Long,
        requireVideo: Boolean,
        isCancelled: () -> Boolean,
    ): List<Pair<Int, String>>

    fun newPipePlayer(
        videoId: String,
        extractionId: Long,
        requireVideo: Boolean,
        priorStreamRejected: Boolean,
        isCancelled: () -> Boolean,
    ): List<Pair<Int, String>>

    fun newPipePlayer(
        videoId: String,
        extractionId: Long,
        requireVideo: Boolean,
        priorStreamRejected: Boolean,
        fastFailOnHead403: Boolean,
        isCancelled: () -> Boolean,
    ): List<Pair<Int, String>>

    fun newPipePlayer(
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
    ): List<Pair<Int, String>>

    fun cancelExtraction(extractionId: Long)

    /**
     * The HLS playlist of a video that is broadcasting live right now, or null when no extractor
     * produced one.
     *
     * Kept apart from [newPipePlayer] on purpose: that path is built for videos of a fixed length,
     * and every tier there rejects a result without the regular audio and video itags — which a
     * live stream never carries, so a perfectly good live extraction looked like a failed one.
     */
    fun liveHlsUrl(videoId: String): String?

    /**
     * Pay the local decoder's one-time setup (current player id, remote player table,
     * player script, QuickJS solver) ahead of the first extraction that needs it, so the
     * first play does not have to. Platforms without a local decoder do nothing.
     */
    fun warmUp()

    /** Signals that URLs extracted for [videoId] failed playback, revoking HEAD trust if skipped. */
    fun onStreamRejected(videoId: String)

    /** Clears per-track tier rejection markers once [videoId] confirms active playback. */
    fun onStreamPlaybackConfirmed(videoId: String)

    /** Clears trusted-tier windows (e.g., on network switch or account change). */
    fun clearHeadTrust()

    /** Lightweight HEAD probe used when direct InnerTube URLs need verification. */
    fun isStreamUrlReachable(url: String): Boolean

    /** Typed HEAD probe differentiating HTTP rejections from transient network timeouts. */
    fun probeStreamUrl(url: String): StreamProbeResult

    /** Non-blocking last known player signatureTimestamp (`sts`) from the local cipher engine. */
    fun cachedSignatureTimestamp(): Int?

    /** Current YouTube player signatureTimestamp (`sts`) from the local cipher engine, if available. */
    fun currentSignatureTimestamp(): Int?

    /** Solve a batch of obfuscated `s` and `n` parameters locally via FaradayCipherEngine. */
    fun decodeSignatureCiphers(
        signatures: List<String>,
        throttlingParameters: List<String>,
    ): DecodedCipherBatch?
}