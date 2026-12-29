package com.maxrave.data.repository

import com.maxrave.common.ITAG
import com.maxrave.common.MERGING_DATA_TYPE
import com.maxrave.common.NetworkCoordinator
import com.maxrave.common.QUALITY
import com.maxrave.common.VIDEO_QUALITY
import com.maxrave.data.db.datasource.LocalDataSource
import com.maxrave.data.mapping.toSponsorSkipSegments
import com.maxrave.data.mapping.toTrack
import com.maxrave.domain.data.entities.NewFormatEntity
import com.maxrave.domain.data.model.browse.album.Track
import com.maxrave.domain.data.model.mediaService.SponsorSkipSegments
import com.maxrave.domain.data.player.LiveStreamRegistry
import com.maxrave.domain.extension.isBefore
import com.maxrave.domain.extension.now
import com.maxrave.domain.extension.plusSeconds
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.repository.CacheRepository
import com.maxrave.domain.repository.StreamRepository
import com.maxrave.domain.utils.MusicVideoType
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint.WatchEndpointMusicSupportedConfigs.WatchEndpointMusicConfig.Companion.MUSIC_VIDEO_TYPE_OMV
import com.maxrave.domain.utils.Resource
import com.maxrave.kotlinytmusicscraper.AudioVariantResolution
import com.maxrave.kotlinytmusicscraper.StreamResolutionException
import com.maxrave.kotlinytmusicscraper.YouTube
import com.maxrave.kotlinytmusicscraper.extractor.StreamHealthRegistry
import com.maxrave.kotlinytmusicscraper.extractor.audioTrackRank
import com.maxrave.kotlinytmusicscraper.extractor.isUrlDurationCompatible
import com.maxrave.kotlinytmusicscraper.models.MediaType
import com.maxrave.kotlinytmusicscraper.models.response.PlayerResponse
import com.maxrave.logger.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal class StreamRepositoryImpl(
    private val localDataSource: LocalDataSource,
    private val youTube: YouTube,
    private val cacheRepository: CacheRepository,
    private val dataStoreManager: DataStoreManager? = null,
) : StreamRepository {
    // For work a resolve starts but playback must not wait for (Tidal metadata).
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Tidal lookups run one at a time and back off after a rate-limit (HTTP 429): precaching
    // resolves several tracks in a burst, and each used to fire its own request.
    private val tidalMutex = Mutex()
    private var tidalCooldownEnd: TimeMark? = null
    private var tidalConsecutive429s: Int = 0
    private var tidalStateHydrated: Boolean = false

    private data class PendingPlaybackPing(
        val playback: String,
        val atr: String,
        val watchTime: String,
        val cpn: String,
        val playlistId: String?,
        val createdAtMs: Long,
    )

    private val pendingPlaybackMutex = Mutex()
    private val pendingPlaybackPings = ArrayDeque<PendingPlaybackPing>()

    private val lastUnrecoverableErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    private val lastOfflineErrors = MutableStateFlow<Set<String>>(emptySet())
    private val deferredCacheEvictions = MutableStateFlow<Set<String>>(emptySet())
    private val updateFormatMutex = Mutex()
    private val inFlightUpdateFormats = mutableSetOf<String>()
    private val updateFormatFailureCooldownUntilMs = mutableMapOf<String, Long>()

    // In-memory snapshot of recently resolved formats so getNewFormat() answers instantaneously
    // without waiting for the async Room insert/fsync on the critical first-play path.
    private val formatStateMutex = Mutex()
    private val formatDbMutex = Mutex()
    private val formatCache = MutableStateFlow<Map<String, Pair<Long, NewFormatEntity>>>(emptyMap())
    private var nextFormatSeq = 0L
    private val verifiedAudioIds = MutableStateFlow<Set<String>>(emptySet())
    private val omvAudioTargetResolver = OmvAudioTargetResolver()
    private val omvMappingPersistMutex = Mutex()
    private val omvMappingJson = Json { ignoreUnknownKeys = true }
    private val omvBackgroundLookupLock = Any()
    private val omvBackgroundLookupInFlight = mutableSetOf<String>()
    private val omvBackgroundLookupSemaphore = Semaphore(2)

    private val trackingJobLock = Any()
    private var trackingResolveSeq = 0L
    private var activeBackgroundTrackingJob: Job? = null
    private val streamCoalescer = InFlightStreamCoalescer<StreamResolveKey, StreamResolveOutcome>(backgroundScope)

    init {
        dataStoreManager?.let {
            activeDataStoreManager = it
            ensurePrefCollectors(it)
        }
        NetworkCoordinator.registerNetworkListener { online, switched ->
            if (online) {
                if (switched) {
                    updateFormatFailureCooldownUntilMs.clear()
                }
                flushPendingPlaybackPingsAsync()
            }
        }
        NetworkCoordinator.registerActiveMediaIdListener { _, newId ->
            drainDeferredCacheEvictionsAsync(newId)
        }
    }

    private fun drainDeferredCacheEvictionsAsync(currentActiveMediaId: String?) {
        val pending = deferredCacheEvictions.value
        if (pending.isEmpty()) return
        val toEvict = pending.filter { it != currentActiveMediaId }
        if (toEvict.isEmpty()) return
        deferredCacheEvictions.update { it - toEvict.toSet() }
        backgroundScope.launch {
            for (id in toEvict) {
                if (id == NetworkCoordinator.activeMediaId) {
                    deferredCacheEvictions.update { it + id }
                } else {
                    runCatching { cacheRepository.removeCachedSong(id) }
                }
            }
        }
    }

    @kotlin.concurrent.Volatile
    private var prefCollectorsStarted = false
    @kotlin.concurrent.Volatile
    private var cachedQuality: String? = null
    @kotlin.concurrent.Volatile
    private var cachedDownloadQuality: String? = null
    @kotlin.concurrent.Volatile
    private var cachedVideoQuality: String? = null
    @kotlin.concurrent.Volatile
    private var cachedVideoDownloadQuality: String? = null
    @kotlin.concurrent.Volatile
    private var cachedPreferredAudioLanguage: String? = null
    @kotlin.concurrent.Volatile
    private var cachedWatchVideo: String? = null
    @kotlin.concurrent.Volatile
    private var cachedSendBackToGoogle: String? = null
    @kotlin.concurrent.Volatile
    private var activeDataStoreManager: DataStoreManager? = null
    @kotlin.concurrent.Volatile
    private var omvMappingsHydrated = false

    private fun ensurePrefCollectors(dataStoreManager: DataStoreManager) {
        activeDataStoreManager = dataStoreManager
        if (prefCollectorsStarted) return
        prefCollectorsStarted = true
        backgroundScope.launch { dataStoreManager.quality.distinctUntilChanged().collect { cachedQuality = it } }
        backgroundScope.launch { dataStoreManager.downloadQuality.distinctUntilChanged().collect { cachedDownloadQuality = it } }
        backgroundScope.launch { dataStoreManager.videoQuality.distinctUntilChanged().collect { cachedVideoQuality = it } }
        backgroundScope.launch { dataStoreManager.videoDownloadQuality.distinctUntilChanged().collect { cachedVideoDownloadQuality = it } }
        backgroundScope.launch { dataStoreManager.preferredAudioLanguage.distinctUntilChanged().collect { cachedPreferredAudioLanguage = it } }
        backgroundScope.launch { dataStoreManager.watchVideoInsteadOfPlayingAudio.distinctUntilChanged().collect { cachedWatchVideo = it } }
        backgroundScope.launch { dataStoreManager.sendBackToGoogle.distinctUntilChanged().collect { cachedSendBackToGoogle = it } }
        backgroundScope.launch {
            dataStoreManager.omvToAtvMappingJson.distinctUntilChanged().collect { raw ->
                hydrateOmvMappingsFromJson(raw)
                omvMappingsHydrated = true
            }
        }
    }

    private suspend fun ensureOmvMappingsHydrated(dataStoreManager: DataStoreManager) {
        if (omvMappingsHydrated) return
        val raw = runCatching { dataStoreManager.omvToAtvMappingJson.first() }.getOrDefault("")
        hydrateOmvMappingsFromJson(raw)
        omvMappingsHydrated = true
    }

    private fun hydrateOmvMappingsFromJson(raw: String) {
        omvAudioTargetResolver.hydratePositiveEntriesJson(raw, omvMappingJson)
    }

    private fun persistOmvMappingsAsync(dataStoreManager: DataStoreManager?) {
        val manager = dataStoreManager ?: activeDataStoreManager ?: return
        val encoded = omvAudioTargetResolver.encodePositiveEntriesJson(omvMappingJson)
        backgroundScope.launch {
            omvMappingPersistMutex.withLock {
                runCatching {
                    manager.setOmvToAtvMappingJson(encoded)
                }
            }
        }
    }

    @OptIn(ExperimentalTime::class)
    private fun scheduleBackgroundOmvLookup(
        videoId: String,
        title: String?,
        artist: String?,
        expectedDurationSec: Int?,
        dataStoreManager: DataStoreManager?,
    ) {
        if (videoId.isBlank()) return
        if (omvAudioTargetResolver.mappedAtvOf(videoId) != null || omvAudioTargetResolver.hasNegativeEntry(videoId)) return
        val nowMs = Clock.System.now().toEpochMilliseconds()
        if (!NetworkCoordinator.isOnline || NetworkCoordinator.isRecentOfflineOrDnsError(nowMs)) return
        val claimed =
            synchronized(omvBackgroundLookupLock) {
                omvBackgroundLookupInFlight.add(videoId)
            }
        if (!claimed) return
        backgroundScope.launch {
            try {
                omvBackgroundLookupSemaphore.withPermit {
                    if (omvAudioTargetResolver.mappedAtvOf(videoId) != null || omvAudioTargetResolver.hasNegativeEntry(videoId)) {
                        return@withPermit
                    }
                    val permitNowMs = Clock.System.now().toEpochMilliseconds()
                    if (!NetworkCoordinator.isOnline || NetworkCoordinator.isRecentOfflineOrDnsError(permitNowMs)) {
                        return@withPermit
                    }
                    when (
                        val outcome =
                            youTube.resolveOfficialAudioVariantResult(
                                videoId = videoId,
                                title = title,
                                artist = artist,
                                expectedDurationSec = expectedDurationSec,
                            )
                    ) {
                        is AudioVariantResolution.Found -> {
                            val atvId = outcome.videoId
                            if (atvId.isNotBlank() && atvId != videoId) {
                                // Only record positive mapping + persist for next play/precache;
                                // never invalidate the active track's format or cache mid-playback.
                                omvAudioTargetResolver.recordPositive(videoId, atvId)
                                persistOmvMappingsAsync(dataStoreManager)
                                Logger.i("Stream", "Background OMV $videoId -> ATV $atvId cached for next play")
                            } else {
                                omvAudioTargetResolver.recordNegative(videoId)
                            }
                        }

                        AudioVariantResolution.NotFound -> {
                            omvAudioTargetResolver.recordNegative(videoId)
                        }

                        is AudioVariantResolution.TransientFailure -> {
                            Logger.d("Stream", "Background OMV -> ATV lookup transiently failed for $videoId (${outcome.reason})")
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Logger.d("Stream", "Background OMV -> ATV lookup aborted for $videoId: ${e.message}")
            } finally {
                synchronized(omvBackgroundLookupLock) {
                    omvBackgroundLookupInFlight.remove(videoId)
                }
            }
        }
    }

    private fun beginBackgroundTrackingResolution(): Long =
        synchronized(trackingJobLock) {
            activeBackgroundTrackingJob?.cancel()
            activeBackgroundTrackingJob = null
            ++trackingResolveSeq
        }

    private fun registerBackgroundTrackingJob(
        resolveSeq: Long,
        job: Job,
    ) {
        synchronized(trackingJobLock) {
            if (trackingResolveSeq != resolveSeq) {
                job.cancel()
            } else {
                activeBackgroundTrackingJob = job
            }
        }
    }

    private suspend fun applyBackgroundTrackingUpdate(
        formatKey: String,
        cpn: String,
        webResponse: PlayerResponse,
    ) {
        val playbackUrl =
            webResponse.playbackTracking?.videostatsPlaybackUrl?.baseUrl?.replace(
                "https://s.youtube.com",
                "https://music.youtube.com",
            )
        val atrUrl =
            webResponse.playbackTracking?.atrUrl?.baseUrl?.replace(
                "https://s.youtube.com",
                "https://music.youtube.com",
            )
        val watchtimeUrl =
            webResponse.playbackTracking?.videostatsWatchtimeUrl?.baseUrl?.replace(
                "https://s.youtube.com",
                "https://music.youtube.com",
            )
        val loudnessDb =
            webResponse.playerConfig
                ?.audioConfig
                ?.loudnessDb
                ?.toFloat()
        formatStateMutex.withLock {
            val currentPair = formatCache.value[formatKey]
            val existing = currentPair?.second
            if (existing != null && existing.cpn == cpn) {
                val updated =
                    existing.copy(
                        playbackTrackingVideostatsPlaybackUrl = playbackUrl,
                        playbackTrackingAtrUrl = atrUrl,
                        playbackTrackingVideostatsWatchtimeUrl = watchtimeUrl,
                        loudnessDb = loudnessDb ?: existing.loudnessDb,
                    )
                formatCache.update { it + (formatKey to (currentPair.first to updated)) }
            }
        }
        formatDbMutex.withLock {
            val currentCpn = formatCache.value[formatKey]?.second?.cpn
            if (currentCpn == null || currentCpn == cpn) {
                localDataSource.updatePlaybackTrackingAndLoudness(
                    videoId = formatKey,
                    cpn = cpn,
                    playbackUrl = playbackUrl,
                    atrUrl = atrUrl,
                    watchtimeUrl = watchtimeUrl,
                    loudnessDb = loudnessDb,
                )
            }
        }
    }

    private suspend fun recordFormatInMemory(newFormat: NewFormatEntity): Pair<Long, NewFormatEntity?> =
        formatStateMutex.withLock {
            val previous = formatCache.value[newFormat.videoId]?.second
            val seq = ++nextFormatSeq
            formatCache.update { current ->
                val trimmed =
                    if (current.size >= 64 && newFormat.videoId !in current) {
                        current - current.keys.first()
                    } else {
                        current
                    }
                trimmed + (newFormat.videoId to (seq to newFormat))
            }
            seq to previous
        }

    override suspend fun insertNewFormat(newFormat: NewFormatEntity) =
        withContext(Dispatchers.IO) {
            val (seq, memStored) = recordFormatInMemory(newFormat)
            val stored = memStored ?: localDataSource.getNewFormat(newFormat.videoId)
            evictIfEncodeChanged(stored, newFormat)
            formatDbMutex.withLock {
                if (formatCache.value[newFormat.videoId]?.first == seq) {
                    localDataSource.insertNewFormat(newFormat)
                }
            }
        }

    private suspend fun evictIfEncodeChanged(
        stored: NewFormatEntity?,
        newFormat: NewFormatEntity,
    ) {
        if (stored != null && shouldEvictForEncodeChange(stored, newFormat)) {
            Logger.w(
                "Stream",
                "Encode changed for ${newFormat.videoId}: itag ${stored.itag} -> ${newFormat.itag}, " +
                    "contentLength ${stored.contentLength} -> ${newFormat.contentLength}, " +
                    "lengthSeconds ${stored.lengthSeconds} -> ${newFormat.lengthSeconds}; evicting cached spans",
            )
            val cleanId = newFormat.videoId.removePrefix(MERGING_DATA_TYPE.VIDEO)
            if (cleanId == NetworkCoordinator.activeMediaId) {
                deferredCacheEvictions.update { it + cleanId }
                Logger.d("Stream", "Deferred cache eviction for actively playing track $cleanId")
            } else {
                cacheRepository.removeCachedSong(cleanId)
            }
        }
    }

    private suspend fun insertNewFormatAsync(
        newFormat: NewFormatEntity,
        onDbInserted: ((String) -> Unit)? = null,
    ) {
        val (seq, memStored) = recordFormatInMemory(newFormat)
        val stored = memStored ?: localDataSource.getNewFormat(newFormat.videoId)
        evictIfEncodeChanged(stored, newFormat)
        backgroundScope.launch {
            try {
                formatDbMutex.withLock {
                    if (formatCache.value[newFormat.videoId]?.first == seq) {
                        localDataSource.insertNewFormat(newFormat)
                    }
                }
            } finally {
                onDbInserted?.invoke(newFormat.videoId)
            }
        }
    }

    override suspend fun prepareAudioStreamForTrack(videoId: String) {
        if (videoId.isBlank() || videoId.startsWith(MERGING_DATA_TYPE.VIDEO)) return
        if (videoId in verifiedAudioIds.value) return
        val manager = activeDataStoreManager ?: dataStoreManager
        if (manager != null) {
            ensurePrefCollectors(manager)
        }
        val watchVideo = cachedWatchVideo ?: manager?.let { runCatching { it.watchVideoInsteadOfPlayingAudio.first() }.getOrNull() }
        if (watchVideo == DataStoreManager.Values.TRUE) return
        withContext(Dispatchers.IO) {
            if (manager != null) {
                ensureOmvMappingsHydrated(manager)
            }
            val song = localDataSource.getSong(videoId) ?: return@withContext
            val storedFormat = formatCache.value[videoId]?.second ?: localDataSource.getNewFormat(videoId)
            val mappedAtv = omvAudioTargetResolver.mappedAtvEntryOf(videoId)
            if (storedFormat == null) {
                if (song.videoType == MUSIC_VIDEO_TYPE_OMV && mappedAtv == null) {
                    cacheRepository.removeCachedSong(videoId)
                }
                return@withContext
            }
            val decision =
                evaluateCachedAudioFormatEviction(
                    songVideoType = song.videoType,
                    songDurationSec = song.durationSeconds,
                    formatLengthSec = storedFormat.lengthSeconds,
                    formatAudioUrl = storedFormat.audioUrl,
                    mappedAtvEntry = mappedAtv,
                )
            when (decision) {
                CachedAudioFormatDecision.KEEP_VERIFIED -> {
                    verifiedAudioIds.update { it + videoId }
                }

                CachedAudioFormatDecision.EVICT_OMV_UPGRADE,
                CachedAudioFormatDecision.EVICT_DURATION_MISMATCH,
                -> {
                    Logger.i(
                        "Stream",
                        "Evicting mismatched OMV/duration cache for $videoId " +
                            "(decision=$decision, songType=${song.videoType}, songDur=${song.durationSeconds}s, " +
                            "formatDur=${storedFormat.lengthSeconds}s, mappedAtv=${mappedAtv?.atvId})",
                    )
                    cacheRepository.removeCachedSong(videoId)
                    invalidateFormat(videoId)
                }
            }
        }
    }

    override suspend fun warmUpDecoder() =
        withContext(Dispatchers.IO) {
            youTube.warmUpDecoder()
        }

    override fun peekCachedLoudnessDb(videoId: String): Float? {
        val cleanId = videoId.removePrefix(MERGING_DATA_TYPE.VIDEO)
        return formatCache.value[cleanId]?.second?.loudnessDb
            ?: formatCache.value[videoId]?.second?.loudnessDb
    }

    override fun getNewFormat(videoId: String): Flow<NewFormatEntity?> =
        flow {
            emit(formatCache.value[videoId]?.second ?: localDataSource.getNewFormat(videoId))
        }.flowOn(Dispatchers.IO)

    override suspend fun getFormatFlow(videoId: String) = localDataSource.getNewFormatAsFlow(videoId)

    override fun getExtractSource(videoId: String): String? = youTube.getExtractSource(videoId)

    @OptIn(ExperimentalTime::class)
    override suspend fun updateFormat(videoId: String) {
        withContext(Dispatchers.IO) {
            val nowMs = Clock.System.now().toEpochMilliseconds()
            if (!NetworkCoordinator.isOnline || NetworkCoordinator.isRecentTransportFailure(nowMs)) {
                Logger.d("UpdateFormat", "Skipping updateFormat for $videoId while offline/recent failure")
                return@withContext
            }
            val acquired =
                updateFormatMutex.withLock {
                    val cooldownUntil = updateFormatFailureCooldownUntilMs[videoId] ?: 0L
                    if (nowMs < cooldownUntil || videoId in inFlightUpdateFormats) {
                        false
                    } else {
                        inFlightUpdateFormats.add(videoId)
                        true
                    }
                }
            if (!acquired) {
                Logger.d("UpdateFormat", "Deduplicated/cooled down updateFormat for $videoId")
                return@withContext
            }
            try {
                val manager = activeDataStoreManager ?: dataStoreManager
                if (manager != null) {
                    ensurePrefCollectors(manager)
                    ensureOmvMappingsHydrated(manager)
                }
                val existing = formatCache.value[videoId]?.second ?: localDataSource.getNewFormat(videoId)
                existing?.let { oldFormat ->
                    Logger.d("Stream", "oldFormatExpired: ${oldFormat.expiredTime}")
                    Logger.d("Stream", "now: ${now()}")
                    Logger.d("Stream", "isExpired: ${oldFormat.expiredTime.isBefore(now())}")
                    if (oldFormat.expiredTime.isBefore(now())) {
                        val mappedAtv = omvAudioTargetResolver.mappedAtvEntryOf(videoId)
                        val resolveId = mappedAtv?.atvId ?: videoId
                        val targetExpectedDuration =
                            if (mappedAtv != null) {
                                mappedAtv.atvDurationSec ?: oldFormat.lengthSeconds
                            } else {
                                oldFormat.lengthSeconds
                            }
                        val knownType = if (mappedAtv != null) "MUSIC_VIDEO_TYPE_ATV" else null
                        val playerResult =
                            withTimeoutOrNull(UPDATE_FORMAT_TIMEOUT_MS) {
                                youTube.player(
                                    videoId = resolveId,
                                    preferredAudioLanguage = cachedPreferredAudioLanguage,
                                    isVideo = false,
                                    preferImmediateDirect =
                                        shouldPreferImmediateDirect(
                                            isVideo = false,
                                            muxed = false,
                                            isLoggedIn = !youTube.cookie.isNullOrBlank(),
                                            requestedItag = oldFormat.itag,
                                        ),
                                    expectedDurationSec = targetExpectedDuration,
                                    knownMusicVideoType = knownType,
                                )
                            }
                        if (playerResult == null) {
                            val failNowMs = Clock.System.now().toEpochMilliseconds()
                            NetworkCoordinator.recordTransportFailure(failNowMs)
                            updateFormatMutex.withLock {
                                updateFormatFailureCooldownUntilMs[videoId] = failNowMs + UPDATE_FORMAT_COOLDOWN_MS
                            }
                            Logger.w(
                                "UpdateFormat",
                                "Timed out updating format for $videoId (target=$resolveId) after ${UPDATE_FORMAT_TIMEOUT_MS}ms; cooling down ${UPDATE_FORMAT_COOLDOWN_MS / 1000}s",
                            )
                            return@let
                        }
                        playerResult
                            .onSuccess { triple ->
                                val response = triple.second
                                val isLive = response.videoDetails?.isLive == true
                                LiveStreamRegistry.recordLiveStatus(videoId, isLive)
                                localDataSource.updateSongLiveStatus(videoId, isLive)
                                if (isLive) {
                                    localDataSource.updateNewFormat(
                                        oldFormat.copy(
                                            expiredTime = now().plusSeconds(-1),
                                            audioUrl = null,
                                            videoUrl = null,
                                        ),
                                    )
                                    return@onSuccess
                                }
                                // The renewal must carry the fresh URLs too. It used to extend
                                // expiredTime and swap the tracking data but keep the old
                                // audioUrl/videoUrl — URLs that had already expired — so the
                                // row claimed to be valid for hours more while holding dead
                                // links, and the next play from it met a phantom 403.
                                val formatList = mutableListOf<PlayerResponse.StreamingData.Format>()
                                formatList.addAll(
                                    response.streamingData?.formats?.filter { it.url.isNullOrEmpty().not() } ?: emptyList(),
                                )
                                formatList.addAll(
                                    response.streamingData?.adaptiveFormats?.filter { it.url.isNullOrEmpty().not() }
                                        ?: emptyList(),
                                )
                                val expectedDur = response.videoDetails?.lengthSeconds?.toIntOrNull() ?: oldFormat.lengthSeconds
                                if (mappedAtv != null && expectedDur != null && expectedDur > 0 && mappedAtv.atvDurationSec != expectedDur) {
                                    omvAudioTargetResolver.recordPositive(videoId, resolveId, expectedDur)
                                    persistOmvMappingsAsync(manager)
                                }
                                val freshAudio =
                                    selectBestAudioFormat(
                                        formats = formatList,
                                        requestedItag = oldFormat.itag,
                                        preferredLanguage = cachedPreferredAudioLanguage,
                                        expectedDurationSec = expectedDur,
                                    )
                                val freshVideo =
                                    formatList.find { it.itag == ITAG.VIDEO_720P }
                                        ?: formatList.find { it.itag == ITAG.VIDEO_360P }
                                        ?: formatList.find { !it.isAudio && it.url.isNullOrEmpty().not() }
                                val hlsManifestUrl = response.streamingData?.hlsManifestUrl
                                val wasMuxed = oldFormat.audioUrl?.let { youTube.isManifestUrl(it) } == true
                                val newAudioUrl = if (wasMuxed) hlsManifestUrl else freshAudio?.url
                                val newVideoUrl = if (wasMuxed) hlsManifestUrl else freshVideo?.url
                                val expiresIn = response.streamingData?.expiresInSeconds?.toLong() ?: 0L
                                val newExpiredTime =
                                    if (newAudioUrl != null && expiresIn > 0L) {
                                        now().plusSeconds(expiresIn)
                                    } else {
                                        now().plusSeconds(-1)
                                    }
                                val updatedFormat =
                                    oldFormat.copy(
                                        expiredTime = newExpiredTime,
                                        audioUrl = newAudioUrl,
                                        videoUrl = newVideoUrl,
                                        contentLength = freshAudio?.contentLength ?: oldFormat.contentLength,
                                        lengthSeconds = expectedDur ?: oldFormat.lengthSeconds,
                                        playbackTrackingVideostatsPlaybackUrl =
                                            response.playbackTracking?.videostatsPlaybackUrl?.baseUrl?.replace(
                                                "https://s.youtube.com",
                                                "https://music.youtube.com",
                                            ),
                                        playbackTrackingAtrUrl =
                                            response.playbackTracking?.atrUrl?.baseUrl?.replace(
                                                "https://s.youtube.com",
                                                "https://music.youtube.com",
                                            ),
                                        playbackTrackingVideostatsWatchtimeUrl =
                                            response.playbackTracking?.videostatsWatchtimeUrl?.baseUrl?.replace(
                                                "https://s.youtube.com",
                                                "https://music.youtube.com",
                                            ),
                                        cpn = triple.first,
                                    )
                                evictIfEncodeChanged(oldFormat, updatedFormat)
                                val (seq, _) = recordFormatInMemory(updatedFormat)
                                formatDbMutex.withLock {
                                    if (formatCache.value[videoId]?.first == seq) {
                                        localDataSource.updateNewFormat(updatedFormat)
                                    }
                                }
                                Logger.d("UpdateFormat", "Updated format for $videoId")
                            }.onFailure { throwable ->
                                if (throwable is CancellationException) throw throwable
                                val isOfflineOrBot =
                                    !NetworkCoordinator.isOnline ||
                                        NetworkCoordinator.isOfflineNetworkError(throwable) ||
                                        (
                                            throwable is StreamResolutionException &&
                                                (
                                                    throwable.reason == StreamResolutionException.Reason.NO_NETWORK ||
                                                        throwable.reason == StreamResolutionException.Reason.BOT_CHECK
                                                )
                                        )
                                if (isOfflineOrBot) {
                                    val failNowMs = Clock.System.now().toEpochMilliseconds()
                                    if (NetworkCoordinator.isOfflineNetworkError(throwable)) {
                                        NetworkCoordinator.recordTransportFailure(failNowMs)
                                    }
                                    updateFormatMutex.withLock {
                                        updateFormatFailureCooldownUntilMs[videoId] = failNowMs + UPDATE_FORMAT_COOLDOWN_MS
                                    }
                                    Logger.d("UpdateFormat", "Skipped/deferred for $videoId: ${throwable.message}")
                                } else if (NetworkCoordinator.isTransientNetworkError(throwable) ||
                                    (
                                        throwable is StreamResolutionException &&
                                            throwable.reason == StreamResolutionException.Reason.EXTRACTOR_EXHAUSTED
                                    )
                                ) {
                                    val failNowMs = Clock.System.now().toEpochMilliseconds()
                                    NetworkCoordinator.recordTransportFailure(failNowMs)
                                    updateFormatMutex.withLock {
                                        updateFormatFailureCooldownUntilMs[videoId] = failNowMs + UPDATE_FORMAT_COOLDOWN_MS
                                    }
                                    Logger.w("UpdateFormat", "Transient error for $videoId: ${throwable.message}")
                                } else {
                                    Logger.e("UpdateFormat", "Error: ${throwable.message}")
                                }
                            }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    updateFormatMutex.withLock {
                        inFlightUpdateFormats.remove(videoId)
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalTime::class)
    override fun getStream(
        dataStoreManager: DataStoreManager,
        videoId: String,
        isDownloading: Boolean,
        isVideo: Boolean,
        muxed: Boolean,
    ): Flow<String?> =
        flow {
            ensurePrefCollectors(dataStoreManager)
            lastUnrecoverableErrors.update { current ->
                if (videoId in current) current - videoId else current
            }
            lastOfflineErrors.update { current ->
                if (videoId in current) current - videoId else current
            }
            if (StreamHealthRegistry.isDefinitiveUnavailable(videoId)) {
                val refusal = "Video unavailable (cached): $videoId"
                lastUnrecoverableErrors.update { current ->
                    val base =
                        if (current.size >= 16 && videoId !in current) {
                            current - current.keys.first()
                        } else {
                            current
                        }
                    base + (videoId to refusal)
                }
                Logger.i("Stream", "Fast-failing definitively unavailable track $videoId")
                emit(null)
                return@flow
            }
            val itag =
                if (isDownloading) {
                    QUALITY.itagOf(cachedDownloadQuality ?: dataStoreManager.downloadQuality.first())
                } else {
                    QUALITY.itagOf(cachedQuality ?: dataStoreManager.quality.first())
                }
            val videoItag =
                if (!muxed) {
                    VIDEO_QUALITY.itags.getOrNull(
                        VIDEO_QUALITY.items.indexOf(
                            if (isDownloading) {
                                cachedVideoDownloadQuality ?: dataStoreManager.videoDownloadQuality.first()
                            } else {
                                cachedVideoQuality ?: dataStoreManager.videoQuality.first()
                            },
                        ),
                    )
                        ?: ITAG.VIDEO_360P
                } else {
                    ITAG.MUXED_360P
                }
            val preferredAudioLanguage =
                cachedPreferredAudioLanguage ?: dataStoreManager.preferredAudioLanguage.first()
            val watchVideoEnabled =
                (cachedWatchVideo ?: dataStoreManager.watchVideoInsteadOfPlayingAudio.first()) == DataStoreManager.Values.TRUE
            val sendTracking =
                (cachedSendBackToGoogle ?: dataStoreManager.sendBackToGoogle.first()) == DataStoreManager.Values.TRUE
            val preferImmediate =
                shouldPreferImmediateDirect(
                    isVideo = isVideo,
                    muxed = muxed,
                    isLoggedIn = !youTube.cookie.isNullOrBlank(),
                    requestedItag = itag,
                )
            val allowAudioUpgrade = !isVideo && !muxed && !watchVideoEnabled
            val localSong =
                if (!isVideo && !muxed) {
                    localDataSource.getSong(videoId)
                } else {
                    null
                }
            val resolveKey =
                StreamResolveKey(
                    videoId = videoId,
                    isVideo = isVideo,
                    muxed = muxed,
                    itag = itag,
                    videoItag = videoItag,
                    preferredAudioLanguage = preferredAudioLanguage,
                )
            val outcome =
                streamCoalescer.getOrStart(resolveKey) {
                    var resolvedUrl: String? = null
                    var unrecoverableReason: String? = null
                    var offlineDetected = false
                    val resolveSeq = beginBackgroundTrackingResolution()
                    val dbInsertedFormatKey = CompletableDeferred<String>()
                    var formatInsertScheduled = false
                    val onBgTrackingUpdate: suspend (String, PlayerResponse) -> Unit = { cpn, webRes ->
                        val targetKey = dbInsertedFormatKey.await()
                        applyBackgroundTrackingUpdate(
                            formatKey = targetKey,
                            cpn = cpn,
                            webResponse = webRes,
                        )
                    }
                    try {
                if (allowAudioUpgrade) {
                    ensureOmvMappingsHydrated(dataStoreManager)
                }
                val isActiveTrack =
                    !isDownloading &&
                        (NetworkCoordinator.activeMediaId == null || videoId == NetworkCoordinator.activeMediaId)
                val initialResolution =
                    omvAudioTargetResolver.resolveInitialTarget(
                        videoId = videoId,
                        localVideoType = localSong?.videoType,
                        allowAudioUpgrade = allowAudioUpgrade,
                        allowBlockingLookup = !isActiveTrack,
                    ) {
                        youTube.resolveOfficialAudioVariantResult(
                            videoId = videoId,
                            title = localSong?.title,
                            artist = localSong?.artistName?.firstOrNull(),
                            expectedDurationSec = localSong?.durationSeconds?.takeIf { it > 0 },
                        )
                    }
                var initialResolveId = initialResolution.targetId
                if (initialResolution.upgradedBeforePlayer && initialResolveId != videoId) {
                    Logger.i("Stream", "Pre-resolved OMV $videoId -> ATV $initialResolveId before extraction")
                    persistOmvMappingsAsync(dataStoreManager)
                } else if (isActiveTrack &&
                    allowAudioUpgrade &&
                    initialResolveId == videoId &&
                    localSong?.videoType == MUSIC_VIDEO_TYPE_OMV
                ) {
                    scheduleBackgroundOmvLookup(
                        videoId = videoId,
                        title = localSong.title,
                        artist = localSong.artistName?.firstOrNull(),
                        expectedDurationSec = localSong.durationSeconds.takeIf { it > 0 },
                        dataStoreManager = dataStoreManager,
                    )
                }
                val expectedSongDuration = localSong?.durationSeconds?.takeIf { it > 0 }
                val primaryExpectedDuration =
                    if (initialResolveId != videoId) {
                        initialResolution.mappedAtvDurationSec
                    } else {
                        expectedSongDuration
                    }
                val primaryMusicVideoType =
                    if (initialResolveId != videoId) {
                        "MUSIC_VIDEO_TYPE_ATV"
                    } else {
                        localSong?.videoType
                    }
                val primaryPlayerResult =
                    youTube.player(
                        initialResolveId,
                        noLogIn = muxed,
                        preferredAudioLanguage = preferredAudioLanguage,
                        isVideo = isVideo || muxed,
                        preferImmediateDirect = preferImmediate,
                        expectedDurationSec = primaryExpectedDuration,
                        knownMusicVideoType = primaryMusicVideoType,
                        sendPlaybackTracking = sendTracking && !isDownloading,
                        backgroundScope = backgroundScope,
                        registerBackgroundJob = { job -> registerBackgroundTrackingJob(resolveSeq, job) },
                        onBackgroundTrackingUpdate = onBgTrackingUpdate,
                        preferredItag = itag,
                    )
                val effectivePlayerResult =
                    if (primaryPlayerResult.isFailure && initialResolveId != videoId) {
                        val failure = primaryPlayerResult.exceptionOrNull()
                        if (failure is CancellationException) throw failure
                        val isNonTargetFailure =
                            !NetworkCoordinator.isOnline ||
                                (
                                    failure != null &&
                                        (
                                            NetworkCoordinator.isOfflineNetworkError(failure) ||
                                                NetworkCoordinator.isTransientNetworkError(failure) ||
                                                (
                                                    failure is StreamResolutionException &&
                                                        (
                                                            failure.reason == StreamResolutionException.Reason.NO_NETWORK ||
                                                                failure.reason == StreamResolutionException.Reason.BOT_CHECK ||
                                                                failure.reason == StreamResolutionException.Reason.EXTRACTOR_EXHAUSTED
                                                        )
                                                )
                                        )
                                )
                        if (isNonTargetFailure) {
                            primaryPlayerResult
                        } else {
                            Logger.w(
                                "Stream",
                                "Pre-resolved ATV $initialResolveId failed for $videoId (${failure?.message}); falling back to original ID",
                            )
                            omvAudioTargetResolver.evictMapping(videoId)
                            persistOmvMappingsAsync(dataStoreManager)
                            initialResolveId = videoId
                            youTube.player(
                                videoId,
                                noLogIn = muxed,
                                preferredAudioLanguage = preferredAudioLanguage,
                                isVideo = isVideo || muxed,
                                preferImmediateDirect = preferImmediate,
                                expectedDurationSec = expectedSongDuration,
                                knownMusicVideoType = localSong?.videoType,
                                sendPlaybackTracking = sendTracking && !isDownloading,
                                backgroundScope = backgroundScope,
                                registerBackgroundJob = { job -> registerBackgroundTrackingJob(resolveSeq, job) },
                                onBackgroundTrackingUpdate = onBgTrackingUpdate,
                                preferredItag = itag,
                            )
                        }
                    } else {
                        primaryPlayerResult
                    }
                effectivePlayerResult
                    .onSuccess { initialData ->
                        var resolvedSourceId = initialResolveId
                        var data = initialData
                        var response = data.second
                        var isLive = response.videoDetails?.isLive == true
                        val initialDur = response.videoDetails?.lengthSeconds?.toIntOrNull()
                        if (resolvedSourceId != videoId &&
                            initialDur != null &&
                            initialDur > 0 &&
                            initialResolution.mappedAtvDurationSec != initialDur
                        ) {
                            omvAudioTargetResolver.recordPositive(videoId, resolvedSourceId, initialDur)
                            persistOmvMappingsAsync(dataStoreManager)
                        }
                        val hasDurationMismatch =
                            resolvedSourceId == videoId &&
                                localSong != null &&
                                localSong.durationSeconds > 0 &&
                                initialDur != null &&
                                abs(initialDur - localSong.durationSeconds) >= 2
                        if (allowAudioUpgrade &&
                            !isLive &&
                            omvAudioTargetResolver.shouldAttemptPostPlayerLookup(
                                videoId = videoId,
                                resolvedSourceId = resolvedSourceId,
                                preResolvedAtvAttempted = initialResolution.preResolvedAtvAttempted,
                                preResolveTransientFailure = initialResolution.preResolveTransientFailure,
                                hasDurationMismatch = hasDurationMismatch,
                            )
                        ) {
                            val shouldTryAudioVariant =
                                localSong?.videoType == MUSIC_VIDEO_TYPE_OMV ||
                                    (data.third == MediaType.Video && !localSong?.albumId.isNullOrEmpty()) ||
                                    hasDurationMismatch
                            if (shouldTryAudioVariant) {
                                val lookupTitle =
                                    localSong?.title?.ifBlank { response.videoDetails?.title ?: "" }?.ifBlank { null }
                                        ?: response.videoDetails?.title?.ifBlank { null }
                                val lookupArtist =
                                    localSong?.artistName?.firstOrNull() ?: response.videoDetails?.author
                                val lookupExpectedDur = localSong?.durationSeconds?.takeIf { it > 0 }
                                if (isActiveTrack) {
                                    scheduleBackgroundOmvLookup(
                                        videoId = videoId,
                                        title = lookupTitle,
                                        artist = lookupArtist,
                                        expectedDurationSec = lookupExpectedDur,
                                        dataStoreManager = dataStoreManager,
                                    )
                                } else {
                                    when (
                                        val outcome =
                                            youTube.resolveOfficialAudioVariantResult(
                                                videoId = videoId,
                                                title = lookupTitle,
                                                artist = lookupArtist,
                                                expectedDurationSec = lookupExpectedDur,
                                            )
                                    ) {
                                        is AudioVariantResolution.Found -> {
                                            val atvId = outcome.videoId
                                            if (atvId.isNotBlank() && atvId != videoId) {
                                                youTube
                                                    .player(
                                                        atvId,
                                                        noLogIn = muxed,
                                                        preferredAudioLanguage = preferredAudioLanguage,
                                                        isVideo = false,
                                                        preferImmediateDirect = preferImmediate,
                                                        expectedDurationSec = null,
                                                        knownMusicVideoType = "MUSIC_VIDEO_TYPE_ATV",
                                                        sendPlaybackTracking = sendTracking && !isDownloading,
                                                        backgroundScope = backgroundScope,
                                                        registerBackgroundJob = { job -> registerBackgroundTrackingJob(resolveSeq, job) },
                                                        onBackgroundTrackingUpdate = onBgTrackingUpdate,
                                                        preferredItag = itag,
                                                    ).onSuccess { atvData ->
                                                        val atvDur = atvData.second.videoDetails?.lengthSeconds?.toIntOrNull()
                                                        Logger.i(
                                                            "Stream",
                                                            "Upgraded OMV stream $videoId (${initialDur}s) -> ATV $atvId (${atvDur}s)",
                                                        )
                                                        cacheRepository.removeCachedSong(videoId)
                                                        omvAudioTargetResolver.recordPositive(videoId, atvId, atvDur)
                                                        persistOmvMappingsAsync(dataStoreManager)
                                                        resolvedSourceId = atvId
                                                        data = atvData
                                                        response = atvData.second
                                                        isLive = response.videoDetails?.isLive == true
                                                    }
                                            }
                                        }

                                        AudioVariantResolution.NotFound -> {
                                            omvAudioTargetResolver.recordNegative(videoId)
                                        }

                                        is AudioVariantResolution.TransientFailure -> {
                                            Logger.w(
                                                "Stream",
                                                "OMV -> ATV lookup failed transiently for $videoId (${outcome.reason}); will retry next play",
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        LiveStreamRegistry.recordLiveStatus(videoId, isLive)
                        // The song row follows, so the LIVE badge and the download gate know too —
                        // including when a broadcast has ended and its recording downloads normally.
                        if (isLive) {
                            localDataSource.updateSongLiveStatus(videoId, true)
                        } else {
                            backgroundScope.launch {
                                localDataSource.updateSongLiveStatus(videoId, false)
                            }
                        }
                        if (isLive && isDownloading) {
                            // Nothing to save: handing an endless HLS playlist to a downloader stores
                            // the playlist text as if it were the song. Emitting nothing fails the
                            // download where the caller resolves its URL.
                            Logger.i("Stream", "$videoId: live stream, refusing download")
                            return@onSuccess
                        }
                        if (isLive) {
                            // A live broadcast plays from its HLS playlist alone, so none of the itag
                            // choice below applies. Nothing about it goes into the format table either:
                            // the playlist URL is good for a few hours and the broadcast may be over by
                            // the next run, so every play resolves it afresh — and the players learn
                            // that it is live from LiveStreamRegistry, recorded just above.
                            val liveHlsUrl = response.streamingData?.hlsManifestUrl
                            Logger.i("Stream", "$videoId: live stream, HLS URL ${if (liveHlsUrl == null) "missing" else "found"}")
                            resolvedUrl = liveHlsUrl
                            return@onSuccess
                        }
                        Logger.d(
                            "Stream",
                            response.streamingData
                                ?.formats
                                ?.map { it.itag }
                                .toString() + " " +
                                response.streamingData
                                    ?.adaptiveFormats
                                    ?.map { it.itag }
                                    .toString(),
                        )
                        val formatList = mutableListOf<PlayerResponse.StreamingData.Format>()
                        formatList.addAll(
                            response.streamingData?.formats?.filter { it.url.isNullOrEmpty().not() } ?: emptyList(),
                        )
                        formatList.addAll(
                            response.streamingData?.adaptiveFormats?.filter { it.url.isNullOrEmpty().not() }
                                ?: emptyList(),
                        )
                        val videoFormat =
                            formatList.find { it.itag == videoItag }
                                ?: formatList.find { it.itag == ITAG.VIDEO_720P }
                                ?: formatList.find { it.itag == ITAG.VIDEO_360P }
                                ?: formatList.find { !it.isAudio && it.url.isNullOrEmpty().not() }
                        val expectedDurationSec =
                            response.videoDetails?.lengthSeconds?.toIntOrNull()
                                ?: localSong?.durationSeconds?.takeIf { it > 0 }
                        val audioFormat =
                            selectBestAudioFormat(
                                formats = formatList,
                                requestedItag = itag,
                                preferredLanguage = preferredAudioLanguage,
                                expectedDurationSec = expectedDurationSec,
                            )
                        var format =
                            if (isVideo) {
                                videoFormat
                            } else {
                                audioFormat
                            }
                        if (format == null) {
                            format = formatList.lastOrNull { it.url.isNullOrEmpty().not() }
                        }
                        if (muxed) {
                            format = formatList
                                .filter {
                                    val url = it.url
                                    url != null && youTube.isManifestUrl(url)
                                }.maxByOrNull { it.width ?: 0 } ?: formatList.find { it.itag == videoItag }
                        }
                        val chosenStreamUrl = format?.url
                        if (!muxed && chosenStreamUrl != null && !isUrlDurationCompatible(chosenStreamUrl, expectedDurationSec)) {
                            Logger.w(
                                "Stream",
                                "Rejected URL with mismatched dur= for $videoId (resolved=$resolvedSourceId, expected=${expectedDurationSec}s)",
                            )
                            youTube.onStreamRejected(resolvedSourceId)
                            resolvedUrl = null
                            return@onSuccess
                        }
                        // One line per resolved stream and never the URL: a googlevideo URL carries the
                        // listener's IP address.
                        val bitrateKbpsTag = format?.bitrate?.takeIf { it > 0 }?.let { " ${(it + 500) / 1000}kbps" } ?: ""
                        val drcTag = if (format?.isDrcAudio == true) ", drc=true" else ", drc=false"
                        val loudnessTag =
                            response.playerConfig
                                ?.audioConfig
                                ?.loudnessDb
                                ?.let { ", loudness=${kotlin.math.round(it * 10.0) / 10.0}dB" }
                                ?: ""
                        Logger.i(
                            "Stream",
                            "$videoId: ${data.third}, itag ${format?.itag} ${format?.mimeType?.substringBefore(';')}$bitrateKbpsTag$drcTag$loudnessTag" +
                                (if (resolvedSourceId != videoId) " [atv=$resolvedSourceId]" else "") +
                                (if (muxed) ", HLS" else "") +
                                ", expires in ${response.streamingData?.expiresInSeconds}s",
                        )
                        val durationSecond = response.videoDetails?.lengthSeconds?.toIntOrNull()
                        if (!isVideo && !muxed) {
                            verifiedAudioIds.update { it + videoId }
                        }
                        if (localSong?.isUnavailable == true) {
                            backgroundScope.launch {
                                runCatching { localDataSource.updateUnavailable(videoId, false) }
                            }
                        }
                        formatInsertScheduled = true
                        insertNewFormatAsync(
                            NewFormatEntity(
                                videoId = if ((isVideo && !muxed) || VIDEO_QUALITY.itags.contains(format?.itag)) "${MERGING_DATA_TYPE.VIDEO}$videoId" else videoId,
                                itag = format?.itag ?: itag,
                                mimeType =
                                    Regex("""([^;]+);\s*codecs=["']([^"']+)["']""")
                                        .find(
                                            format?.mimeType ?: "",
                                        )?.groupValues
                                        ?.getOrNull(1) ?: format?.mimeType ?: "",
                                codecs =
                                    Regex("""([^;]+);\s*codecs=["']([^"']+)["']""")
                                        .find(
                                            format?.mimeType ?: "",
                                        )?.groupValues
                                        ?.getOrNull(2) ?: format?.mimeType ?: "",
                                bitrate = format?.bitrate,
                                sampleRate = format?.audioSampleRate,
                                contentLength = format?.contentLength,
                                loudnessDb =
                                    response.playerConfig
                                        ?.audioConfig
                                        ?.loudnessDb
                                        ?.toFloat(),
                                lengthSeconds = durationSecond,
                                playbackTrackingVideostatsPlaybackUrl =
                                    response.playbackTracking?.videostatsPlaybackUrl?.baseUrl?.replace(
                                        "https://s.youtube.com",
                                        "https://music.youtube.com",
                                    ),
                                playbackTrackingAtrUrl =
                                    response.playbackTracking?.atrUrl?.baseUrl?.replace(
                                        "https://s.youtube.com",
                                        "https://music.youtube.com",
                                    ),
                                playbackTrackingVideostatsWatchtimeUrl =
                                    response.playbackTracking?.videostatsWatchtimeUrl?.baseUrl?.replace(
                                        "https://s.youtube.com",
                                        "https://music.youtube.com",
                                    ),
                                cpn = data.first,
                                expiredTime = now().plusSeconds(response.streamingData?.expiresInSeconds?.toLong() ?: 0L),
                                audioUrl = if (muxed) response.streamingData?.hlsManifestUrl else format?.url,
                                videoUrl = if (muxed) response.streamingData?.hlsManifestUrl else videoFormat?.url,
                                bpm = null,
                                musicKey = null,
                                keyScale = null,
                            ),
                            onDbInserted = { insertedKey ->
                                dbInsertedFormatKey.complete(insertedKey)
                            },
                        )
                        // AutoMix metadata from the Tidal official API (BPM/key) is fetched
                        // only after the format is stored, in the background: it used to be
                        // awaited inline here, so every fresh resolve paid a Tidal search —
                        // plus an OAuth fetch on the first song of a run — before the stream
                        // URL could be emitted and the player could start, for data nothing
                        // in playback itself needs.
                        if (!TIDAL_DISABLED && !isDownloading && !isVideo && durationSecond != null && data.third == MediaType.Song) {
                            fetchTidalMetadataAsync(
                                videoId = videoId,
                                title = response.videoDetails?.title ?: "",
                                author = response.videoDetails?.author ?: "",
                                durationSecond = durationSecond,
                            )
                        }
                        if (muxed) {
                            resolvedUrl = response.streamingData?.hlsManifestUrl
                        } else {
                            resolvedUrl =
                                format?.url?.let { url ->
                                    val cpnSuffix = if (data.first != null && !url.contains("cpn=")) "&cpn=${data.first}" else ""
                                    url + cpnSuffix
                                }
                        }
                    }.onFailure {
                        if (it is CancellationException) throw it
                        val failureKind = classifyStreamFailure(it, NetworkCoordinator.isOnline)
                        if (failureKind == StreamFailureKind.NO_NETWORK) {
                            offlineDetected = true
                        }
                        if (failureKind == StreamFailureKind.UNRECOVERABLE) {
                            unrecoverableReason = it.message ?: "YouTube refused $videoId"
                            if (!com.maxrave.common.isLocalDeviceAudioId(videoId) && !LiveStreamRegistry.isLive(videoId)) {
                                backgroundScope.launch {
                                    runCatching { localDataSource.updateUnavailable(videoId, true) }
                                }
                            }
                        }
                        when (failureKind) {
                            StreamFailureKind.NO_NETWORK ->
                                Logger.w("Stream", "Offline/no-network resolving $videoId: ${it.message}")
                            StreamFailureKind.BOT_CHECK ->
                                Logger.w("Stream", "Temporary bot verification resolving $videoId: ${it.message}")
                            StreamFailureKind.TRANSIENT_EXTRACTOR ->
                                Logger.w("Stream", "Transient extractor exhaustion resolving $videoId: ${it.message}")
                            StreamFailureKind.UNRECOVERABLE ->
                                Logger.w("Stream", "Unrecoverable stream failure resolving $videoId: ${it.message}")
                            StreamFailureKind.OTHER ->
                                Logger.e("Stream", "Error resolving $videoId: ${it.message}")
                        }
                        resolvedUrl = null
                    }
                    } finally {
                        if (!formatInsertScheduled && !dbInsertedFormatKey.isCompleted) {
                            dbInsertedFormatKey.cancel()
                        }
                    }
                    StreamResolveOutcome(
                        url = resolvedUrl,
                        unrecoverableReason = unrecoverableReason,
                        offlineDetected = offlineDetected,
                    )
                }
            if (outcome.offlineDetected) {
                lastOfflineErrors.update { current -> current + videoId }
            }
            outcome.unrecoverableReason?.let { reason ->
                lastUnrecoverableErrors.update { current ->
                    val base =
                        if (current.size >= 16 && videoId !in current) {
                            current - current.keys.first()
                        } else {
                            current
                        }
                    base + (videoId to reason)
                }
            }
            emit(outcome.url)
        }.flowOn(Dispatchers.IO)

    @OptIn(ExperimentalTime::class)
    private suspend fun enqueuePendingPlaybackPing(ping: PendingPlaybackPing) {
        pendingPlaybackMutex.withLock {
            val cutoffMs = ping.createdAtMs - PENDING_PLAYBACK_PING_TTL_MS
            while (pendingPlaybackPings.isNotEmpty() && pendingPlaybackPings.first().createdAtMs < cutoffMs) {
                pendingPlaybackPings.removeFirst()
            }
            pendingPlaybackPings.removeAll { it.cpn == ping.cpn }
            while (pendingPlaybackPings.size >= PENDING_PLAYBACK_PING_MAX) {
                pendingPlaybackPings.removeFirst()
            }
            pendingPlaybackPings.addLast(ping)
        }
    }

    @OptIn(ExperimentalTime::class)
    private fun flushPendingPlaybackPingsAsync() {
        backgroundScope.launch {
            val toRetry =
                pendingPlaybackMutex.withLock {
                    val nowMs = Clock.System.now().toEpochMilliseconds()
                    val valid = pendingPlaybackPings.filter { nowMs - it.createdAtMs <= PENDING_PLAYBACK_PING_TTL_MS }
                    pendingPlaybackPings.clear()
                    valid
                }
            if (toRetry.isEmpty()) return@launch
            for ((index, ping) in toRetry.withIndex()) {
                if (!NetworkCoordinator.isOnline) {
                    requeueRemainingPings(toRetry.drop(index))
                    return@launch
                }
                youTube
                    .initPlayback(ping.playback, ping.atr, ping.watchTime, ping.cpn, ping.playlistId)
                    .onSuccess {
                        Logger.d("InitPlayback", "Resent queued playback ping for cpn=${ping.cpn}")
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        if (NetworkCoordinator.isTransientNetworkError(err)) {
                            Logger.w("InitPlayback", "Queued playback ping still failing (${err.message}); keeping pending")
                            requeueRemainingPings(toRetry.drop(index))
                            return@launch
                        }
                    }
            }
        }
    }

    @OptIn(ExperimentalTime::class)
    private suspend fun requeueRemainingPings(remaining: List<PendingPlaybackPing>) {
        if (remaining.isEmpty()) return
        val nowMs = Clock.System.now().toEpochMilliseconds()
        pendingPlaybackMutex.withLock {
            for (item in remaining) {
                if (nowMs - item.createdAtMs <= PENDING_PLAYBACK_PING_TTL_MS &&
                    pendingPlaybackPings.none { it.cpn == item.cpn }
                ) {
                    if (pendingPlaybackPings.size >= PENDING_PLAYBACK_PING_MAX) {
                        pendingPlaybackPings.removeFirst()
                    }
                    pendingPlaybackPings.addLast(item)
                }
            }
        }
    }

    @OptIn(ExperimentalTime::class)
    override fun initPlayback(
        playback: String,
        atr: String,
        watchTime: String,
        cpn: String,
        playlistId: String?,
    ): Flow<Pair<Int, Float>> =
        flow {
            if (!NetworkCoordinator.isOnline) {
                enqueuePendingPlaybackPing(
                    PendingPlaybackPing(
                        playback = playback,
                        atr = atr,
                        watchTime = watchTime,
                        cpn = cpn,
                        playlistId = playlistId,
                        createdAtMs = Clock.System.now().toEpochMilliseconds(),
                    ),
                )
                Logger.d("InitPlayback", "Queued playback ping while offline (cpn=$cpn)")
                emit(Pair(0, 0f))
                return@flow
            }
            youTube
                .initPlayback(playback, atr, watchTime, cpn, playlistId)
                .onSuccess { response ->
                    emit(response)
                }.onFailure {
                    if (it is CancellationException) throw it
                    if (NetworkCoordinator.isTransientNetworkError(it)) {
                        enqueuePendingPlaybackPing(
                            PendingPlaybackPing(
                                playback = playback,
                                atr = atr,
                                watchTime = watchTime,
                                cpn = cpn,
                                playlistId = playlistId,
                                createdAtMs = Clock.System.now().toEpochMilliseconds(),
                            ),
                        )
                        Logger.w("InitPlayback", "Transient failure (${it.message}); queued retry for cpn=$cpn")
                    } else {
                        Logger.e("InitPlayback", "Error: ${it.message}")
                    }
                    emit(Pair(0, 0f))
                }
        }.flowOn(Dispatchers.IO)

    override fun updateWatchTimeFull(
        watchTime: String,
        cpn: String,
        playlistId: String?,
    ): Flow<Int> =
        flow {
            runCatching {
                youTube
                    .updateWatchTimeFull(watchTime, cpn, playlistId)
                    .onSuccess { response ->
                        emit(response)
                    }.onFailure {
                        if (it is CancellationException) throw it
                        Logger.d("WatchTime", "updateWatchTimeFull failed: ${it.message}")
                        emit(0)
                    }
            }.onFailure {
                if (it is CancellationException) throw it
            }
        }.flowOn(Dispatchers.IO)

    override fun updateWatchTime(
        playbackTrackingVideostatsWatchtimeUrl: String,
        watchTimeList: ArrayList<Float>,
        cpn: String,
        playlistId: String?,
    ): Flow<Int> =
        flow {
            runCatching {
                youTube
                    .updateWatchTime(
                        playbackTrackingVideostatsWatchtimeUrl,
                        watchTimeList,
                        cpn,
                        playlistId,
                    ).onSuccess { response ->
                        emit(response)
                    }.onFailure {
                        if (it is CancellationException) throw it
                        Logger.d("WatchTime", "updateWatchTime failed: ${it.message}")
                        emit(0)
                    }
            }.onFailure {
                if (it is CancellationException) throw it
            }
        }.flowOn(Dispatchers.IO)

    override fun getSkipSegments(videoId: String): Flow<Resource<List<SponsorSkipSegments>>> =
        flow {
            youTube
                .getSkipSegments(videoId)
                .onSuccess { data ->
                    emit(Resource.Success(data.map { it.toSponsorSkipSegments() }))
                }.onFailure {
                    if (it is CancellationException) throw it
                    emit(Resource.Error(it.message ?: "Unknown error"))
                }
        }.flowOn(Dispatchers.IO)

    override fun getFullMetadata(videoId: String): Flow<Resource<Track>> =
        flow {
            Logger.d("getFullMetadata", "videoId: $videoId")
            youTube
                .getFullMetadata(videoId)
                .onSuccess {
                    emit(Resource.Success(it.toTrack()))
                }.onFailure {
                    if (it is CancellationException) throw it
                    if (!NetworkCoordinator.isOnline || NetworkCoordinator.isOfflineNetworkError(it)) {
                        Logger.d("getFullMetadata", "Offline/deferred for $videoId: ${it.message}")
                    } else {
                        Logger.w("getFullMetadata", "Error: ${it.message}")
                    }
                    emit(Resource.Error(it.message ?: "Unknown error"))
                }
        }.flowOn(Dispatchers.IO)

    override fun is403Url(url: String) = flow { emit(youTube.is403Url(url)) }.flowOn(Dispatchers.IO)

    override suspend fun invalidateFormat(videoId: String) {
        withContext(Dispatchers.IO) {
            val existing = formatCache.value[videoId]?.second ?: localDataSource.getNewFormat(videoId)
            existing?.let { format ->
                Logger.d("Stream", "Invalidating cached format for $videoId")
                val expired = format.copy(expiredTime = now().plusSeconds(-1))
                val (seq, _) = recordFormatInMemory(expired)
                formatDbMutex.withLock {
                    if (formatCache.value[videoId]?.first == seq) {
                        localDataSource.updateNewFormat(expired)
                    }
                }
            }
        }
    }

    override suspend fun invalidateAllFormats() {
        youTube.clearExtractorTrust()
        val expiredAt = now().plusSeconds(-1)
        withContext(Dispatchers.IO) {
            formatStateMutex.withLock {
                formatCache.update { current ->
                    current.mapValues { (_, pair) ->
                        pair.first to pair.second.copy(expiredTime = expiredAt)
                    }
                }
            }
            formatDbMutex.withLock {
                val expired = localDataSource.expireAllNewFormats(expiredAt)
                Logger.d("Stream", "Expired all stored format URLs ($expired rows, metadata preserved)")
            }
        }
    }

    override suspend fun invalidateAllFormatsExcept(exceptVideoIds: Set<String>) {
        if (exceptVideoIds.isEmpty()) {
            invalidateAllFormats()
            return
        }
        val expiredAt = now().plusSeconds(-1)
        withContext(Dispatchers.IO) {
            formatStateMutex.withLock {
                formatCache.update { current ->
                    current.mapValues { (key, pair) ->
                        if (key in exceptVideoIds) pair else pair.first to pair.second.copy(expiredTime = expiredAt)
                    }
                }
            }
            formatDbMutex.withLock {
                val expired = localDataSource.expireAllNewFormatsExcept(exceptVideoIds.toList(), expiredAt)
                Logger.d("Stream", "Expired stored format URLs except $exceptVideoIds ($expired rows, metadata preserved)")
            }
        }
    }

    override suspend fun clearUnavailableStatus(videoId: String) =
        withContext(Dispatchers.IO) {
            StreamHealthRegistry.clearDefinitiveUnavailable(videoId)
            lastUnrecoverableErrors.update { current ->
                if (videoId in current) current - videoId else current
            }
            localDataSource.updateUnavailable(videoId, false)
        }

    override fun consumeLastUnrecoverableError(videoId: String): String? {
        var message: String? = null
        lastUnrecoverableErrors.update { current ->
            message = current[videoId]
            if (videoId in current) current - videoId else current
        }
        return message
    }

    override fun consumeLastOfflineError(videoId: String): Boolean {
        var wasOffline = false
        lastOfflineErrors.update { current ->
            wasOffline = videoId in current
            if (wasOffline) current - videoId else current
        }
        return wasOffline
    }

    override suspend fun invalidateFormatIfUrlMatches(
        videoId: String,
        failedUrl: String?,
    ) {
        if (failedUrl.isNullOrBlank()) {
            invalidateFormat(videoId)
            return
        }
        withContext(Dispatchers.IO) {
            formatStateMutex.withLock {
                val format =
                    formatCache.value[videoId]?.second
                        ?: localDataSource.getNewFormat(videoId)
                        ?: return@withLock
                val storedMatches = format.audioUrl == failedUrl || format.videoUrl == failedUrl
                if (!storedMatches) {
                    Logger.d("Stream", "Skipping format invalidation for $videoId (stored URL already replaced)")
                    return@withLock
                }
                Logger.d("Stream", "Invalidating matching cached format for $videoId")
                val expired = format.copy(expiredTime = now().plusSeconds(-1))
                val (seq, _) = recordFormatInMemory(expired)
                formatDbMutex.withLock {
                    if (formatCache.value[videoId]?.first == seq) {
                        localDataSource.updateNewFormat(expired)
                    }
                }
            }
        }
    }

    override fun onStreamRejected(videoId: String) {
        val cleanId = videoId.removePrefix(MERGING_DATA_TYPE.VIDEO)
        youTube.onStreamRejected(cleanId)
        omvAudioTargetResolver.mappedAtvOf(cleanId)?.let { mappedAtvId ->
            if (mappedAtvId != cleanId) {
                youTube.onStreamRejected(mappedAtvId)
            }
        }
    }

    override fun onStreamPlaybackConfirmed(videoId: String) {
        val cleanId = videoId.removePrefix(MERGING_DATA_TYPE.VIDEO)
        youTube.onStreamPlaybackConfirmed(cleanId)
        omvAudioTargetResolver.mappedAtvOf(cleanId)?.let { mappedAtvId ->
            if (mappedAtvId != cleanId) {
                youTube.onStreamPlaybackConfirmed(mappedAtvId)
            }
        }
    }

    @OptIn(ExperimentalTime::class)
    private suspend fun ensureTidalCooldownHydrated() {
        if (tidalStateHydrated) return
        tidalStateHydrated = true
        val manager = activeDataStoreManager ?: return
        val raw = runCatching { manager.getString(TIDAL_429_STATE_KEY).firstOrNull() }.getOrNull()
        val parsed = parseTidal429State(raw, Clock.System.now().toEpochMilliseconds())
        if (parsed != null) {
            val (remainingMs, streak) = parsed
            tidalConsecutive429s = streak
            tidalCooldownEnd = TimeSource.Monotonic.markNow() + remainingMs.milliseconds
        } else if (!raw.isNullOrBlank()) {
            runCatching { manager.putString(TIDAL_429_STATE_KEY, "") }
        }
    }

    /**
     * The Tidal BPM/key lookup for AutoMix, run in the background after a resolve:
     * searches Tidal and patches the stored format row once the answer arrives. Currently
     * disabled via [TIDAL_DISABLED] while preserving the implementation and persisted schema.
     */
    @OptIn(ExperimentalTime::class)
    private fun fetchTidalMetadataAsync(
        videoId: String,
        title: String,
        author: String,
        durationSecond: Int,
    ) {
        if (TIDAL_DISABLED) return
        backgroundScope.launch {
            tidalMutex.withLock {
                ensureTidalCooldownHydrated()
                if (tidalCooldownEnd?.hasPassedNow() == false) {
                    Logger.d("Stream", "Tidal metadata skipped for $videoId: rate-limit cooldown")
                    return@withLock
                }
                // Already stored by an earlier resolve: nothing to fetch.
                if (localDataSource.getNewFormat(videoId)?.bpm != null) return@withLock
                val q =
                    "$title $author"
                        .replace(
                            Regex("\\((feat\\.|ft.|cùng với|con|mukana|com|avec|合作音乐人: ) "),
                            " ",
                        ).replace(
                            Regex("( và | & | и | e | und |, |和| dan)"),
                            " ",
                        ).replace("  ", " ")
                        .replace(Regex("([()])"), "")
                        .replace(".", " ")
                        .replace("  ", " ")
                Logger.d("Stream", "Search Tidal metadata for: $q")
                youTube
                    .searchTidalMetadata(q, durationSecond)
                    .onSuccess { metadata ->
                        if (tidalConsecutive429s > 0 || tidalCooldownEnd != null) {
                            tidalConsecutive429s = 0
                            tidalCooldownEnd = null
                            runCatching { activeDataStoreManager?.putString(TIDAL_429_STATE_KEY, "") }
                        }
                        Logger.d("Stream", "Tidal metadata: $metadata")
                        formatDbMutex.withLock {
                            localDataSource.updateNewFormatTidalMetadata(
                                videoId = videoId,
                                bpm = metadata.bpm,
                                musicKey = metadata.musicKey,
                                keyScale = metadata.keyScale,
                            )
                        }
                        formatStateMutex.withLock {
                            formatCache.update { current ->
                                val existing = current[videoId] ?: return@update current
                                current + (
                                    videoId to (
                                        existing.first to
                                            existing.second.copy(
                                                bpm = metadata.bpm,
                                                musicKey = metadata.musicKey,
                                                keyScale = metadata.keyScale,
                                            )
                                    )
                                )
                            }
                        }
                    }.onFailure {
                        if (it is CancellationException) throw it
                        val msg = it.message.orEmpty()
                        if (msg.contains("429")) {
                            tidalConsecutive429s++
                            val cooldownSec = computeTidal429CooldownSeconds(tidalConsecutive429s)
                            tidalCooldownEnd = TimeSource.Monotonic.markNow() + cooldownSec.seconds
                            val untilEpochMs = Clock.System.now().toEpochMilliseconds() + cooldownSec * 1000L
                            runCatching {
                                activeDataStoreManager?.putString(
                                    TIDAL_429_STATE_KEY,
                                    formatTidal429State(untilEpochMs, tidalConsecutive429s),
                                )
                            }
                            Logger.w(
                                "Stream",
                                "Tidal rate-limited (429): pausing metadata lookups for ${cooldownSec}s (streak=$tidalConsecutive429s)",
                            )
                        } else if (msg.contains("Unable to resolve host", ignoreCase = true) ||
                            msg.contains("No address associated with hostname", ignoreCase = true)
                        ) {
                            Logger.d("Stream", "Tidal metadata skipped for $videoId while offline ($msg)")
                        } else {
                            // Expected for songs Tidal does not know: no stacktrace.
                            Logger.w("Stream", "Tidal metadata unavailable for $videoId: $msg")
                        }
                    }
            }
        }
    }

    private companion object {
        const val TIDAL_DISABLED = true
        const val TIDAL_COOLDOWN_SECONDS = 120
        const val TIDAL_429_STATE_KEY = "tidal_429_state"
        const val PENDING_PLAYBACK_PING_MAX = 3
        const val PENDING_PLAYBACK_PING_TTL_MS = 10 * 60 * 1000L
        const val UPDATE_FORMAT_TIMEOUT_MS = 12_000L
    }
}

internal const val UPDATE_FORMAT_COOLDOWN_MS = 5 * 60 * 1_000L

internal enum class CachedAudioFormatDecision {
    KEEP_VERIFIED,
    EVICT_OMV_UPGRADE,
    EVICT_DURATION_MISMATCH,
}

internal fun evaluateCachedAudioFormatEviction(
    songVideoType: String?,
    songDurationSec: Int,
    formatLengthSec: Int?,
    formatAudioUrl: String?,
    mappedAtvEntry: OmvAudioTargetResolver.PositiveMapping?,
): CachedAudioFormatDecision {
    val urlDocId = formatAudioUrl?.let { extractUrlQueryParam(it, "docid") }
    if (mappedAtvEntry != null) {
        if (urlDocId != null && urlDocId != mappedAtvEntry.atvId) {
            return CachedAudioFormatDecision.EVICT_OMV_UPGRADE
        }
        val mappedAtvDur = mappedAtvEntry.atvDurationSec
        val matchesMappedDur =
            mappedAtvDur != null &&
                mappedAtvDur > 0 &&
                formatLengthSec != null &&
                abs(formatLengthSec - mappedAtvDur) < 2
        val matchesDocIdAndFormatDur =
            urlDocId == mappedAtvEntry.atvId &&
                (mappedAtvDur == null || formatLengthSec == null || abs(formatLengthSec - mappedAtvDur) < 2) &&
                (formatAudioUrl == null || formatLengthSec == null || isUrlDurationCompatible(formatAudioUrl, formatLengthSec))
        val matchesLegacyEntry =
            urlDocId == null &&
                mappedAtvDur == null &&
                formatLengthSec != null &&
                (formatAudioUrl == null || isUrlDurationCompatible(formatAudioUrl, formatLengthSec))
        if (matchesMappedDur || matchesDocIdAndFormatDur || matchesLegacyEntry) {
            return CachedAudioFormatDecision.KEEP_VERIFIED
        }
    }
    val durationMismatch =
        songDurationSec > 0 &&
            formatLengthSec != null &&
            abs(formatLengthSec - songDurationSec) >= 2
    if (durationMismatch) {
        return CachedAudioFormatDecision.EVICT_DURATION_MISMATCH
    }
    return CachedAudioFormatDecision.KEEP_VERIFIED
}

private fun extractUrlQueryParam(
    url: String,
    name: String,
): String? {
    val queryStart = url.indexOf('?')
    if (queryStart < 0 || queryStart + 1 >= url.length) return null
    val query = url.substring(queryStart + 1).substringBefore('#')
    for (part in query.split('&')) {
        val eqIdx = part.indexOf('=')
        if (eqIdx > 0 && part.substring(0, eqIdx) == name) {
            return part.substring(eqIdx + 1).takeIf { it.isNotBlank() }
        }
    }
    return null
}

internal fun parseTidal429State(
    raw: String?,
    nowEpochMs: Long,
): Pair<Long, Int>? {
    if (raw.isNullOrBlank()) return null
    val parts = raw.split(':')
    if (parts.size != 2) return null
    val untilMs = parts[0].toLongOrNull() ?: return null
    val streak = parts[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
    val remainingMs = untilMs - nowEpochMs
    if (remainingMs <= 0L) return null
    return remainingMs to streak
}

internal fun formatTidal429State(
    untilEpochMs: Long,
    streak: Int,
): String = "$untilEpochMs:$streak"

internal fun computeTidal429CooldownSeconds(consecutive429s: Int): Int =
    when {
        consecutive429s <= 1 -> 120
        consecutive429s == 2 -> 600
        consecutive429s == 3 -> 1800
        else -> 3600
    }

internal fun selectBestAudioFormat(
    formats: List<PlayerResponse.StreamingData.Format>,
    requestedItag: Int,
    preferredLanguage: String?,
    expectedDurationSec: Int?,
): PlayerResponse.StreamingData.Format? {
    val candidates =
        formats
            .filter { format ->
                format.isAudio &&
                    !format.url.isNullOrEmpty() &&
                    isUrlDurationCompatible(format.url!!, expectedDurationSec)
            }.sortedBy { format ->
                audioTrackRank(
                    url = format.url!!,
                    preferredLanguage = preferredLanguage,
                    isDrcFlag = format.isDrc == true,
                )
            }
    if (candidates.isEmpty()) return null

    val nonDrcCandidates = candidates.filterNot { it.isDrcAudio }
    val audioTwinItag = ITAG.highQualityTwinOf(requestedItag)

    fun List<PlayerResponse.StreamingData.Format>.pickTier(): PlayerResponse.StreamingData.Format? =
        firstOrNull { it.itag == requestedItag }
            ?: audioTwinItag?.let { twin -> firstOrNull { it.itag == twin } }
            ?: firstOrNull { it.itag == ITAG.AUDIO_OPUS_MEDIUM }
            ?: firstOrNull { it.itag == ITAG.AUDIO_AAC_MEDIUM }
            ?: maxByOrNull { it.bitrate }

    return nonDrcCandidates.pickTier() ?: candidates.pickTier()
}

internal fun isPremiumOnlyAudioItag(itag: Int): Boolean =
    itag == ITAG.AUDIO_OPUS_HIGH || itag == ITAG.AUDIO_AAC_HIGH

internal fun shouldPreferImmediateDirect(
    isVideo: Boolean,
    muxed: Boolean,
    isLoggedIn: Boolean,
    requestedItag: Int,
): Boolean = !isVideo && !muxed && !(isLoggedIn && isPremiumOnlyAudioItag(requestedItag))

internal enum class StreamFailureKind {
    NO_NETWORK,
    BOT_CHECK,
    TRANSIENT_EXTRACTOR,
    UNRECOVERABLE,
    OTHER,
}

internal const val ENCODE_CONTENT_LENGTH_MIN_TOLERANCE_BYTES = 16_384L
internal const val ENCODE_CONTENT_LENGTH_TOLERANCE_RATIO = 0.01

/**
 * Returns true when a newly resolved format represents a materially different encode than [stored]
 * and cached spans should be evicted. Minor CDN/client variance (<= max(16 KB, 1%)) on the same
 * `itag` and duration (`|diff| < 2s`) does NOT trigger eviction.
 */
internal fun shouldEvictForEncodeChange(
    stored: NewFormatEntity?,
    newFormat: NewFormatEntity,
): Boolean {
    if (stored == null) return false
    if (stored.itag != newFormat.itag) return true
    val oldDuration = stored.lengthSeconds
    val newDuration = newFormat.lengthSeconds
    if (oldDuration != null && newDuration != null && abs(oldDuration - newDuration) >= 2) {
        return true
    }
    val oldLen = stored.contentLength
    val newLen = newFormat.contentLength
    if (oldLen != null && newLen != null) {
        val diff = abs(oldLen - newLen)
        val tolerance = maxOf(ENCODE_CONTENT_LENGTH_MIN_TOLERANCE_BYTES, (oldLen * ENCODE_CONTENT_LENGTH_TOLERANCE_RATIO).toLong())
        if (diff > tolerance) return true
    }
    return false
}

internal fun classifyStreamFailure(
    throwable: Throwable,
    isOnline: Boolean,
): StreamFailureKind {
    if (throwable is StreamResolutionException) {
        return when (throwable.reason) {
            StreamResolutionException.Reason.NO_NETWORK -> StreamFailureKind.NO_NETWORK
            StreamResolutionException.Reason.BOT_CHECK -> StreamFailureKind.BOT_CHECK
            StreamResolutionException.Reason.EXTRACTOR_EXHAUSTED ->
                if (isOnline) StreamFailureKind.TRANSIENT_EXTRACTOR else StreamFailureKind.NO_NETWORK
            StreamResolutionException.Reason.REFUSED_BY_YOUTUBE,
            StreamResolutionException.Reason.UNAVAILABLE,
            ->
                if (!isOnline || NetworkCoordinator.isOfflineNetworkError(throwable)) {
                    StreamFailureKind.NO_NETWORK
                } else {
                    StreamFailureKind.UNRECOVERABLE
                }
        }
    }
    return if (!isOnline || NetworkCoordinator.isOfflineNetworkError(throwable)) {
        StreamFailureKind.NO_NETWORK
    } else {
        StreamFailureKind.OTHER
    }
}

internal data class StreamResolveKey(
    val videoId: String,
    val isVideo: Boolean,
    val muxed: Boolean,
    val itag: Int,
    val videoItag: Int,
    val preferredAudioLanguage: String?,
)

internal data class StreamResolveOutcome(
    val url: String?,
    val unrecoverableReason: String? = null,
    val offlineDetected: Boolean = false,
)

/**
 * Coalesces concurrent in-flight stream resolutions for identical [StreamResolveKey]s.
 * Uses subscriber ref-counting so cancelling one caller (e.g. fast skip in the player) does not
 * abort a shared resolution still awaited by another caller (e.g. DownloadManager).
 */
internal class InFlightStreamCoalescer<K, V>(
    private val scope: CoroutineScope,
) {
    private class Entry<V>(
        val deferred: CompletableDeferred<V>,
        var job: Job? = null,
        var subscribers: Int = 0,
    )

    private val mutex = Mutex()
    private val entries = mutableMapOf<K, Entry<V>>()

    suspend fun getOrStart(
        key: K,
        resolve: suspend () -> V,
    ): V {
        val entry =
            mutex.withLock {
                val existing = entries[key]
                if (existing != null && !existing.deferred.isCompleted && existing.job?.isCancelled != true) {
                    existing.subscribers++
                    existing
                } else {
                    val created = Entry<V>(deferred = CompletableDeferred(), subscribers = 1)
                    entries[key] = created
                    val job =
                        scope.launch {
                            try {
                                val result = resolve()
                                created.deferred.complete(result)
                            } catch (e: CancellationException) {
                                created.deferred.cancel(e)
                                throw e
                            } catch (t: Throwable) {
                                created.deferred.completeExceptionally(t)
                            } finally {
                                mutex.withLock {
                                    if (entries[key] === created) {
                                        entries.remove(key)
                                    }
                                }
                            }
                        }
                    created.job = job
                    created
                }
            }
        return try {
            entry.deferred.await()
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    entry.subscribers--
                    if (entry.subscribers <= 0 && !entry.deferred.isCompleted) {
                        if (entries[key] === entry) {
                            entries.remove(key)
                        }
                        entry.job?.cancel()
                    }
                }
            }
        }
    }
}
