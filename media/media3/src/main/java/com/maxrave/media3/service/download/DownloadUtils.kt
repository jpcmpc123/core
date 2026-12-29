package com.maxrave.media3.service.download

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.DatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadNotificationHelper
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.Requirements
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.maxrave.common.ITAG
import com.maxrave.common.MERGING_DATA_TYPE
import com.maxrave.common.NetworkCoordinator
import com.maxrave.common.QUALITY
import com.maxrave.common.VIDEO_QUALITY
import com.maxrave.domain.data.entities.DownloadState
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.player.LiveStreamRegistry
import com.maxrave.domain.extension.now
import com.maxrave.domain.extension.plusSeconds
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.handler.DownloadHandler
import com.maxrave.domain.repository.OfflineArtworkStore
import com.maxrave.domain.repository.SongRepository
import com.maxrave.domain.repository.StreamRepository
import com.maxrave.domain.utils.isLive
import com.maxrave.logger.Logger
import com.maxrave.media3.di.sharedMediaOkHttpClient
import com.maxrave.media3.extension.isFullyCached
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

private const val DOWNLOAD_STORED_URL_EXPIRY_MARGIN_SECONDS = 600L
private const val DOWNLOAD_RESOLVE_TIMEOUT_MS = 25_000L
private const val DOWNLOAD_NETWORK_RESOLVE_SPACING_MS = 250L
private const val ORPHAN_PRUNE_DELAY_MS = 2_000L
private const val DOWNLOAD_STALL_CHECK_INTERVAL_MS = 60_000L
private const val DOWNLOAD_STALL_MAX_CYCLES = 3
internal const val MAX_BATCH_DOWNLOAD_DURATION_SECONDS = 3_600
private val DEAD_DOWNLOAD_HTTP_STATUS_CODES = setOf(403, 404, 410)
private val INCOMPLETE_STARTUP_STATES =
    setOf(
        Download.STATE_QUEUED,
        Download.STATE_DOWNLOADING,
        Download.STATE_STOPPED,
        Download.STATE_RESTARTING,
    )

internal fun parseDurationSeconds(duration: String?): Int? {
    val raw = duration?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val parts = raw.split(':')
    if (parts.size !in 2..3) return null
    var total = 0L
    for (part in parts) {
        val value = part.toLongOrNull() ?: return null
        if (value < 0L) return null
        total = total * 60L + value
    }
    return total.takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt()
}

internal fun shouldCleanupIncompleteDownloadOnStartup(
    downloadState: Int,
    durationSeconds: Int?,
): Boolean {
    if (downloadState == Download.STATE_COMPLETED) return false
    if (downloadState == Download.STATE_STOPPED) return true
    return downloadState in INCOMPLETE_STARTUP_STATES &&
        durationSeconds != null &&
        durationSeconds > MAX_BATCH_DOWNLOAD_DURATION_SECONDS
}

internal class DownloadStallTracker(
    private val maxStallCycles: Int = DOWNLOAD_STALL_MAX_CYCLES,
) {
    private data class ProgressSnapshot(
        var lastBytes: Long,
        var stallCycles: Int,
    )

    private val snapshots = HashMap<String, ProgressSnapshot>()

    fun recordProgress(
        id: String,
        bytesDownloaded: Long,
    ): Boolean {
        val existing = snapshots[id]
        if (existing == null || bytesDownloaded > existing.lastBytes) {
            snapshots[id] = ProgressSnapshot(lastBytes = bytesDownloaded, stallCycles = 0)
            return false
        }
        existing.stallCycles += 1
        return existing.stallCycles >= maxStallCycles
    }

    fun retainActive(activeIds: Set<String>) {
        snapshots.keys.retainAll(activeIds)
    }

    fun clear(id: String) {
        snapshots.remove(id)
    }
}

/**
 * Returns true when a track already cached in full inside `playerCache` may be copied directly to
 * `downloadCache` without hitting the network:
 * - If [storedItag] is known: audio accepts the exact [requestedDownloadItag] or its
 *   [ITAG.highQualityTwinOf]; video requires the exact [requestedDownloadItag].
 * - If [storedItag] is missing from Room: promote only when [requestedDownloadItag] equals
 *   [streamQualityItag], otherwise fetch the requested download quality from the network.
 */
internal fun isPlayerCacheCompatibleForDownload(
    storedItag: Int?,
    requestedDownloadItag: Int,
    streamQualityItag: Int,
    isVideo: Boolean,
): Boolean {
    if (storedItag != null) {
        return if (isVideo) {
            storedItag == requestedDownloadItag
        } else {
            storedItag == requestedDownloadItag || storedItag == ITAG.highQualityTwinOf(requestedDownloadItag)
        }
    }
    return requestedDownloadItag == streamQualityItag
}

/**
 * Thrown when a track is permanently undownloadable (live broadcast, deleted/UNPLAYABLE video).
 * Because this does not extend [IOException], Media3's [DownloadManager] fails the task on the
 * first attempt instead of wasting `minRetryCount` retries on a dead item.
 */
internal class UnrecoverableDownloadException(
    val videoId: String,
    val reason: String,
    val isLiveStream: Boolean = false,
) : RuntimeException("Cannot download $videoId: $reason")

internal fun combineDownloadStates(
    audioState: Int?,
    videoState: Int?,
): Int {
    if (audioState == Download.STATE_REMOVING || videoState == Download.STATE_REMOVING) {
        return DownloadState.STATE_NOT_DOWNLOADED
    }
    return when (audioState to videoState) {
        Download.STATE_COMPLETED to Download.STATE_COMPLETED,
        Download.STATE_COMPLETED to null,
        -> DownloadState.STATE_DOWNLOADED

        Download.STATE_FAILED to Download.STATE_FAILED,
        Download.STATE_FAILED to null,
        null to Download.STATE_FAILED,
        Download.STATE_COMPLETED to Download.STATE_FAILED,
        Download.STATE_FAILED to Download.STATE_COMPLETED,
        -> DownloadState.STATE_NOT_DOWNLOADED

        Download.STATE_QUEUED to Download.STATE_QUEUED,
        Download.STATE_QUEUED to null,
        null to Download.STATE_QUEUED,
        Download.STATE_STOPPED to Download.STATE_STOPPED,
        Download.STATE_STOPPED to null,
        null to Download.STATE_STOPPED,
        -> DownloadState.STATE_PREPARING

        null to Download.STATE_COMPLETED -> DownloadState.STATE_DOWNLOADING
        else -> DownloadState.STATE_DOWNLOADING
    }
}

@UnstableApi
private class DownloadHttpErrorDataSource(
    private val upstream: DataSource,
    private val onDeadHttpResponse: (mediaId: String) -> Unit,
) : DataSource {
    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.uri.scheme == null) {
            throw IOException("playerCache span evicted mid-copy for ${dataSpec.key}")
        }
        return try {
            upstream.open(dataSpec)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (e.responseCode in DEAD_DOWNLOAD_HTTP_STATUS_CODES) {
                dataSpec.key?.takeIf { it.isNotBlank() }?.let(onDeadHttpResponse)
            }
            throw e
        }
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int = upstream.read(buffer, offset, length)

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        upstream.close()
    }
}

/** Tracks `playerCache` removals deferred while a song is actively playing. */
internal class DeferredPlayerCacheEvictions(
    private val removeResource: (String) -> Unit,
) {
    private val pending = ConcurrentHashMap.newKeySet<String>()

    fun evictOrDefer(
        resourceId: String,
        activeMediaId: String?,
    ): Boolean {
        val cleanId = resourceId.removePrefix(MERGING_DATA_TYPE.VIDEO)
        return if (cleanId == activeMediaId) {
            pending.add(resourceId)
            false
        } else {
            pending.remove(resourceId)
            removeResource(resourceId)
            true
        }
    }

    fun drain(currentActiveMediaId: String?): Int {
        var drained = 0
        for (id in pending.toList()) {
            val cleanId = id.removePrefix(MERGING_DATA_TYPE.VIDEO)
            if (cleanId != currentActiveMediaId && pending.remove(id)) {
                removeResource(id)
                drained++
            }
        }
        return drained
    }

    fun pendingIds(): Set<String> = pending.toSet()
}

@UnstableApi
internal class DownloadUtils(
    private val context: Context,
    private val playerCache: SimpleCache,
    private val downloadCache: SimpleCache,
    private val dataStoreManager: DataStoreManager,
    private val streamRepository: StreamRepository,
    private val songRepository: SongRepository,
    databaseProvider: DatabaseProvider,
    proxy: Proxy? = null,
    private val offlineArtworkStore: OfflineArtworkStore? = null,
) : DownloadHandler {
    private val coroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val networkResolveMutex = Mutex()
    @Volatile
    private var lastNetworkResolveAtMs: Long = 0L
    private val deferredEvictions = DeferredPlayerCacheEvictions { id -> runCatching { playerCache.removeResource(id) } }
    private var pruneArtworkJob: Job? = null

    private val _permanentFailures = MutableStateFlow<Map<String, String>>(emptyMap())
    override val permanentFailures: StateFlow<Map<String, String>> = _permanentFailures.asStateFlow()

    override fun clearPermanentFailure(videoId: String) {
        _permanentFailures.update { current ->
            if (videoId in current) current - videoId else current
        }
    }

    override fun isFullyDownloaded(videoId: String): Boolean = downloadCache.isFullyCached(videoId, 0L)

    private val downloadHttpClient =
        sharedMediaOkHttpClient
            .newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .proxy(proxy)
            .build()

    private val upstreamFactory =
        DataSource.Factory {
            DownloadHttpErrorDataSource(
                upstream = OkHttpDataSource.Factory(downloadHttpClient).createDataSource(),
                onDeadHttpResponse = { mediaId ->
                    val cleanId = mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO)
                    Logger.w("Download", "HTTP 403/404/410 while downloading $mediaId; invalidating stored URL for retry")
                    runBlocking(Dispatchers.IO) {
                        streamRepository.invalidateFormat(mediaId)
                        if (cleanId != mediaId) {
                            streamRepository.invalidateFormat(cleanId)
                        }
                    }
                    streamRepository.onStreamRejected(cleanId)
                },
            )
        }

    private val dataSourceFactory =
        ResolvingDataSource.Factory(
            CacheDataSource
                .Factory()
                .setCache(playerCache)
                .setCacheWriteDataSinkFactory(null)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .setUpstreamDataSourceFactory(upstreamFactory),
        ) { dataSpec ->
            val mediaId = dataSpec.key ?: error("No media id")
            val cleanId = mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO)
            Logger.d("Stream", mediaId)
            Logger.d("Stream", mediaId.startsWith(MERGING_DATA_TYPE.VIDEO).toString())
            // Already downloaded in full: hand the DataSpec back untouched so the enclosing
            // CacheDataSource reads straight off disk without hitting the network.
            if (downloadCache.isFullyCached(mediaId, dataSpec.position)) {
                Logger.d("Stream", "Already downloaded $mediaId")
                return@Factory dataSpec
            }

            // Already cached in full in playerCache: copy straight to downloadCache without any
            // network/extractor calls when the stored encode matches the download quality.
            val isVideoTrack = mediaId.contains(MERGING_DATA_TYPE.VIDEO)
            if (playerCache.isFullyCached(mediaId, dataSpec.position)) {
                val canPromote =
                    runBlocking(Dispatchers.IO) {
                        if (!isVideoTrack && dataSpec.position == 0L) {
                            streamRepository.prepareAudioStreamForTrack(mediaId)
                        }
                        if (!playerCache.isFullyCached(mediaId, dataSpec.position)) {
                            return@runBlocking false
                        }
                        val storedFormat =
                            if (isVideoTrack) {
                                streamRepository.getNewFormat(mediaId).lastOrNull()
                            } else {
                                streamRepository.getNewFormat(mediaId).lastOrNull()
                            }
                        val requestedDownloadItag =
                            if (isVideoTrack) {
                                VIDEO_QUALITY.itags.getOrNull(
                                    VIDEO_QUALITY.items.indexOf(dataStoreManager.videoDownloadQuality.first()),
                                ) ?: ITAG.VIDEO_360P
                            } else {
                                QUALITY.itagOf(dataStoreManager.downloadQuality.first())
                            }
                        val streamQualityItag =
                            if (isVideoTrack) {
                                VIDEO_QUALITY.itags.getOrNull(
                                    VIDEO_QUALITY.items.indexOf(dataStoreManager.videoQuality.first()),
                                ) ?: ITAG.VIDEO_360P
                            } else {
                                QUALITY.itagOf(dataStoreManager.quality.first())
                            }
                        isPlayerCacheCompatibleForDownload(
                            storedItag = storedFormat?.itag,
                            requestedDownloadItag = requestedDownloadItag,
                            streamQualityItag = streamQualityItag,
                            isVideo = isVideoTrack,
                        )
                    }
                if (canPromote && playerCache.isFullyCached(mediaId, dataSpec.position)) {
                    Logger.i("Download", "Promoting $mediaId from playerCache to downloadCache")
                    return@Factory dataSpec
                }
            }

            var dataSpecReturn: DataSpec = dataSpec
            var resolved = false
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(DOWNLOAD_RESOLVE_TIMEOUT_MS) {
                    if (isVideoTrack) {
                        (streamRepository.getNewFormat(mediaId).lastOrNull() ?: streamRepository.getNewFormat(cleanId).lastOrNull())?.let {
                            val videoUrl = it.videoUrl
                            if (videoUrl != null && it.expiredTime > now().plusSeconds(DOWNLOAD_STORED_URL_EXPIRY_MARGIN_SECONDS)) {
                                Logger.d("Stream", videoUrl)
                                Logger.d("Stream", "Video from format")
                                dataSpecReturn = dataSpec.withUri(videoUrl.toUri())
                                resolved = true
                                return@withTimeoutOrNull
                            }
                        }
                        networkResolveMutex.withLock {
                            val waitMs = DOWNLOAD_NETWORK_RESOLVE_SPACING_MS - (System.currentTimeMillis() - lastNetworkResolveAtMs)
                            if (waitMs > 0L) delay(waitMs)
                            (streamRepository.getNewFormat(mediaId).lastOrNull() ?: streamRepository.getNewFormat(cleanId).lastOrNull())?.let {
                                val videoUrl = it.videoUrl
                                if (videoUrl != null && it.expiredTime > now().plusSeconds(DOWNLOAD_STORED_URL_EXPIRY_MARGIN_SECONDS)) {
                                    Logger.d("Stream", "Video from format (rechecked)")
                                    dataSpecReturn = dataSpec.withUri(videoUrl.toUri())
                                    resolved = true
                                    return@withLock
                                }
                            }
                            lastNetworkResolveAtMs = System.currentTimeMillis()
                            streamRepository
                                .getStream(
                                    dataStoreManager,
                                    cleanId,
                                    isDownloading = true,
                                    isVideo = true,
                                ).lastOrNull()
                                ?.let {
                                    dataSpecReturn = dataSpec.withUri(it.toUri())
                                    resolved = true
                                }
                        }
                    } else {
                        streamRepository.getNewFormat(mediaId).lastOrNull()?.let {
                            val audioUrl = it.audioUrl
                            if (audioUrl != null && it.expiredTime > now().plusSeconds(DOWNLOAD_STORED_URL_EXPIRY_MARGIN_SECONDS)) {
                                Logger.d("Stream", audioUrl)
                                Logger.d("Stream", "Audio from format")
                                dataSpecReturn = dataSpec.withUri(audioUrl.toUri())
                                resolved = true
                                return@withTimeoutOrNull
                            }
                        }
                        networkResolveMutex.withLock {
                            val waitMs = DOWNLOAD_NETWORK_RESOLVE_SPACING_MS - (System.currentTimeMillis() - lastNetworkResolveAtMs)
                            if (waitMs > 0L) delay(waitMs)
                            streamRepository.getNewFormat(mediaId).lastOrNull()?.let {
                                val audioUrl = it.audioUrl
                                if (audioUrl != null && it.expiredTime > now().plusSeconds(DOWNLOAD_STORED_URL_EXPIRY_MARGIN_SECONDS)) {
                                    Logger.d("Stream", "Audio from format (rechecked)")
                                    dataSpecReturn = dataSpec.withUri(audioUrl.toUri())
                                    resolved = true
                                    return@withLock
                                }
                            }
                            lastNetworkResolveAtMs = System.currentTimeMillis()
                            streamRepository
                                .getStream(
                                    dataStoreManager,
                                    mediaId,
                                    isDownloading = true,
                                    isVideo = false,
                                ).lastOrNull()
                                ?.let {
                                    dataSpecReturn = dataSpec.withUri(it.toUri())
                                    resolved = true
                                }
                        }
                    }
                }
            }
            if (!resolved) {
                if (LiveStreamRegistry.isLive(cleanId)) {
                    val reason = "it is a live stream"
                    recordPermanentFailure(cleanId, reason)
                    Logger.i("Stream", "Cannot download $mediaId: $reason")
                    throw UnrecoverableDownloadException(cleanId, reason, isLiveStream = true)
                }
                val refusal = streamRepository.consumeLastUnrecoverableError(cleanId)
                if (refusal != null) {
                    recordPermanentFailure(cleanId, refusal)
                    Logger.w("Stream", "Cannot download $mediaId (unrecoverable): $refusal")
                    throw UnrecoverableDownloadException(cleanId, refusal, isLiveStream = false)
                }
                val reason = "failed to resolve stream URL"
                Logger.w("Stream", "Cannot download $mediaId: $reason")
                throw IOException("Cannot download $mediaId: $reason")
            }
            return@Factory dataSpecReturn
        }

    private fun recordPermanentFailure(
        videoId: String,
        reason: String,
    ) {
        _permanentFailures.update { current ->
            val trimmed =
                if (current.size >= 128 && videoId !in current) {
                    current - current.keys.first()
                } else {
                    current
                }
            trimmed + (videoId to reason)
        }
    }

    val downloadNotificationHelper =
        DownloadNotificationHelper(
            context,
            MusicDownloadService.Companion.CHANNEL_ID,
        )
    val downloadManager: DownloadManager =
        DownloadManager(
            context,
            databaseProvider,
            downloadCache,
            dataSourceFactory,
            Executor(Runnable::run),
        ).apply {
            maxParallelDownloads = 2
            minRetryCount = 3
            requirements = Requirements(Requirements.NETWORK)
            addListener(
                MusicDownloadService.TerminalStateNotificationHelper(
                    context = context,
                    notificationHelper = downloadNotificationHelper,
                    summaryNotificationId = MusicDownloadService.NOTIFICATION_ID + 1,
                    scope = coroutineScope,
                    isSmartDownload = { videoId ->
                        songRepository.getSongById(videoId).lastOrNull()?.category == SongEntity.SMART_DOWNLOAD
                    },
                ),
            )
        }
    private var _downloads = MutableStateFlow<Map<String, Pair<DownloadHandler.Download?, DownloadHandler.Download?>>>(emptyMap())

    // Audio / Video
    override val downloads: StateFlow<Map<String, Pair<DownloadHandler.Download?, DownloadHandler.Download?>>>
        get() = _downloads
    private val _downloadTask = MutableStateFlow<Map<String, Int>>(emptyMap())
    override val downloadTask: StateFlow<Map<String, Int>> get() = _downloadTask
    val downloadingVideoIds = MutableStateFlow<MutableSet<String>>(mutableSetOf())

    /**
     * Use thumbnail to check video or audio. The video stream is fetched only while
     * "play video instead of audio" is on: playback merges it in for nothing else.
     */
    override suspend fun downloadTrack(
        videoId: String,
        title: String,
        thumbnail: String,
    ) {
        clearPermanentFailure(videoId)
        // Every download path ends here, so this is where a broadcast already known to be live
        // is turned away. One not known yet is refused when its stream resolves.
        val existingSong = songRepository.getSongById(videoId).lastOrNull()
        if (existingSong?.isLive == true) {
            Logger.i("Download", "$videoId is a live stream, not downloading")
            recordPermanentFailure(videoId, "live stream")
            songRepository.updateDownloadState(videoId, DownloadState.STATE_NOT_DOWNLOADED)
            return
        }
        if (existingSong?.isUnavailable == true) {
            Logger.i("Download", "$videoId is unavailable, not downloading")
            recordPermanentFailure(videoId, "unavailable")
            songRepository.updateDownloadState(videoId, DownloadState.STATE_NOT_DOWNLOADED)
            return
        }
        if (isFullyDownloaded(videoId)) {
            persistArtworkAsync(thumbnail)
            songRepository.updateDownloadState(videoId, DownloadState.STATE_DOWNLOADED)
            _downloadTask.update { it + (videoId to DownloadState.STATE_DOWNLOADED) }
            return
        }
        var isVideo = false
        if (dataStoreManager.watchVideoInsteadOfPlayingAudio.first() == DataStoreManager.Values.TRUE) {
            val request =
                ImageRequest
                    .Builder(context)
                    .data(thumbnail)
                    .size(64, 64)
                    .diskCachePolicy(CachePolicy.ENABLED)
                    .build()
            val imageResult =
                try {
                    context.imageLoader.execute(request)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            if (imageResult?.image?.height != imageResult?.image?.width && imageResult?.image != null) {
                isVideo = true
            }
        }
        val downloadRequest =
            DownloadRequest
                .Builder(videoId, videoId.toUri())
                .setData(title.toByteArray())
                .setCustomCacheKey(videoId)
                .build()
        val sent = sendAddDownload(downloadRequest)
        if (!sent) {
            songRepository.updateDownloadState(videoId, DownloadState.STATE_NOT_DOWNLOADED)
            return
        }
        persistArtworkAsync(thumbnail)
        if (isVideo) {
            val id = MERGING_DATA_TYPE.VIDEO + videoId
            val downloadRequestVideo =
                DownloadRequest
                    .Builder(id, id.toUri())
                    .setData("Video $title".toByteArray())
                    .setCustomCacheKey(id)
                    .build()
            sendAddDownload(downloadRequestVideo)
        }
    }

    private fun persistArtworkAsync(thumbnail: String) {
        val store = offlineArtworkStore ?: return
        if (thumbnail.isBlank()) return
        coroutineScope.launch {
            runCatching { store.ensureCached(thumbnail) }
        }
    }

    private fun scheduleOrphanArtworkPrune(removedVideoId: String? = null) {
        val store = offlineArtworkStore ?: return
        pruneArtworkJob?.cancel()
        pruneArtworkJob =
            coroutineScope.launch {
                // Allow Media3/DB state updates to settle and coalesce batch removals.
                delay(ORPHAN_PRUNE_DELAY_MS)
                runCatching {
                    val activeUrls = LinkedHashSet<String>()
                    songRepository
                        .getDownloadedSongs()
                        .firstOrNull()
                        .orEmpty()
                        .forEach { song ->
                            if (song.videoId != removedVideoId) {
                                song.thumbnails?.takeIf { it.isNotBlank() }?.let(activeUrls::add)
                            }
                        }
                    val cachedIds =
                        playerCache.keys.filter { key ->
                            !key.startsWith(MERGING_DATA_TYPE.VIDEO) && playerCache.isFullyCached(key, 0L)
                        }
                    if (cachedIds.isNotEmpty()) {
                        songRepository
                            .getSongsByListVideoId(cachedIds)
                            .firstOrNull()
                            .orEmpty()
                            .forEach { song ->
                                song.thumbnails?.takeIf { it.isNotBlank() }?.let(activeUrls::add)
                            }
                    }
                    val removed = store.pruneOrphans(activeUrls)
                    if (removed > 0) {
                        Logger.d("Download", "Pruned $removed orphan offline artwork file(s)")
                    }
                }
            }
    }

    /**
     * [DownloadService.sendAddDownload] starts the download service; with the app in the
     * background (a smart download queued by a sync, say) the start is refused with an
     * [IllegalStateException] on Android 8+/12+, which used to crash the caller. The
     * request is dropped instead — it can be queued again from the foreground.
     */
    private fun sendAddDownload(request: DownloadRequest): Boolean =
        try {
            DownloadService.sendAddDownload(
                context,
                MusicDownloadService::class.java,
                request,
                false,
            )
            true
        } catch (e: IllegalStateException) {
            Logger.e("Download", "Could not start the download service for ${request.id}", e)
            false
        }

    override fun removeDownload(videoId: String) {
        clearPermanentFailure(videoId)
        try {
            DownloadService.sendRemoveDownload(
                context,
                MusicDownloadService::class.java,
                videoId,
                false,
            )
            val id = MERGING_DATA_TYPE.VIDEO + videoId
            DownloadService.sendRemoveDownload(
                context,
                MusicDownloadService::class.java,
                id,
                false,
            )
        } catch (e: IllegalStateException) {
            Logger.w("Download", "Could not start DownloadService for removeDownload($videoId); removing directly: ${e.message}")
            downloadManager.removeDownload(videoId)
            downloadManager.removeDownload(MERGING_DATA_TYPE.VIDEO + videoId)
        }
        scheduleOrphanArtworkPrune(removedVideoId = videoId)
    }

    override fun removeAllDownloads() {
        _permanentFailures.value = emptyMap()
        _downloads.value = emptyMap()
        _downloadTask.value = emptyMap()
        downloadingVideoIds.value = mutableSetOf()
        downloadManager.removeAllDownloads()
        scheduleOrphanArtworkPrune()
    }

    init {
        coroutineScope.launch {
            var previousIds = emptySet<String>()
            val previousStates = HashMap<String, Int>()
            downloads.collect { download ->
                // A song that left the map was removed (onDownloadRemoved, removeAllDownloads).
                (previousIds - download.keys).forEach { videoId ->
                    previousStates.remove(videoId)
                    _downloadTask.update { it + (videoId to DownloadState.STATE_NOT_DOWNLOADED) }
                    downloadingVideoIds.update {
                        it.toMutableSet().apply { remove(videoId) }
                    }
                    songRepository.updateDownloadState(videoId, DownloadState.STATE_NOT_DOWNLOADED)
                }
                previousIds = download.keys.toSet()

                val taskUpdates = HashMap<String, Int>()
                val changedStates = ArrayList<Pair<String, Int>>()
                download.forEach { (videoId, pair) ->
                    val combineState = combineDownloadStates(pair.first?.state, pair.second?.state)
                    if (_downloadTask.value[videoId] != combineState) {
                        taskUpdates[videoId] = combineState
                    }
                    if (previousStates[videoId] != combineState) {
                        previousStates[videoId] = combineState
                        changedStates.add(videoId to combineState)
                    }
                }
                if (taskUpdates.isNotEmpty()) {
                    _downloadTask.update { it + taskUpdates }
                }
                for ((videoId, combineState) in changedStates) {
                    when (combineState) {
                        DownloadState.STATE_DOWNLOADED -> {
                            downloadingVideoIds.update { it.toMutableSet().apply { remove(videoId) } }
                            songRepository.updateDownloadState(videoId, DownloadState.STATE_DOWNLOADED)
                        }
                        DownloadState.STATE_DOWNLOADING -> {
                            downloadingVideoIds.update { it.toMutableSet().apply { add(videoId) } }
                            songRepository.updateDownloadState(videoId, DownloadState.STATE_DOWNLOADING)
                        }
                        DownloadState.STATE_NOT_DOWNLOADED -> {
                            downloadingVideoIds.update { it.toMutableSet().apply { remove(videoId) } }
                            songRepository.updateDownloadState(videoId, DownloadState.STATE_NOT_DOWNLOADED)
                        }
                        DownloadState.STATE_PREPARING -> {
                            songRepository.updateDownloadState(videoId, DownloadState.STATE_PREPARING)
                        }
                    }
                }
            }
        }

        // Pair Audio and Video, log pending summary, and drop zombie STATE_STOPPED entries.
        val result = mutableMapOf<String, Pair<DownloadHandler.Download?, DownloadHandler.Download?>>()
        val stoppedToRemove = mutableListOf<String>()
        val incompleteToInspect = mutableListOf<Pair<String, String>>()
        val pendingSummary = mutableListOf<String>()
        downloadManager.downloadIndex.getDownloads().use { cursor ->
            while (cursor.moveToNext()) {
                val dl = cursor.download
                val id = dl.request.id
                val isVideo = id.contains(MERGING_DATA_TYPE.VIDEO)
                val songId = if (isVideo) id.removePrefix(MERGING_DATA_TYPE.VIDEO) else id
                if (dl.state == Download.STATE_STOPPED) {
                    stoppedToRemove += id
                    continue
                }
                if (dl.state in INCOMPLETE_STARTUP_STATES) {
                    incompleteToInspect += id to songId
                    if (pendingSummary.size < 5) {
                        pendingSummary += "$id(state=${dl.state},bytes=${dl.bytesDownloaded}/${dl.contentLength})"
                    }
                }
                result[songId] =
                    if (isVideo) {
                        result[songId]?.copy(second = DownloadHandler.Download(dl.state))
                            ?: Pair(null, DownloadHandler.Download(dl.state))
                    } else {
                        result[songId]?.copy(first = DownloadHandler.Download(dl.state))
                            ?: Pair(DownloadHandler.Download(dl.state), null)
                    }
            }
        }
        if (stoppedToRemove.isNotEmpty()) {
            Logger.i("Download", "Removing ${stoppedToRemove.size} zombie STATE_STOPPED download(s) on startup: ${stoppedToRemove.take(5).joinToString()}")
            stoppedToRemove.forEach { id -> runCatching { downloadManager.removeDownload(id) } }
        }
        if (incompleteToInspect.isNotEmpty()) {
            Logger.i("Download", "Startup pending downloads=${incompleteToInspect.size}: ${pendingSummary.joinToString()}")
            coroutineScope.launch {
                for ((id, songId) in incompleteToInspect) {
                    runCatching {
                        val current = downloadManager.downloadIndex.getDownload(id) ?: return@runCatching
                        if (current.state == Download.STATE_COMPLETED) return@runCatching
                        val song = songRepository.getSongById(songId).lastOrNull() ?: return@runCatching
                        val durationSec = song.durationSeconds.takeIf { it > 0 } ?: parseDurationSeconds(song.duration)
                        if (shouldCleanupIncompleteDownloadOnStartup(current.state, durationSec)) {
                            Logger.w(
                                "Download",
                                "Removing incomplete oversized download $id (${durationSec}s > ${MAX_BATCH_DOWNLOAD_DURATION_SECONDS}s) on startup",
                            )
                            recordPermanentFailure(songId, "exceeds 60 min batch limit")
                            downloadManager.removeDownload(id)
                        }
                    }
                }
            }
        }
        // Lightweight stall watchdog: runs ONLY while Media3 has active downloads (0 wakeups when idle).
        val stallWatchdogLock = Any()
        var stallWatchdogJob: Job? = null
        fun ensureStallWatchdogRunning() {
            synchronized(stallWatchdogLock) {
                if (downloadManager.currentDownloads.isEmpty()) return
                if (stallWatchdogJob?.isActive == true) return
                stallWatchdogJob =
                    coroutineScope.launch {
                        val tracker = DownloadStallTracker()
                        try {
                            while (true) {
                                delay(DOWNLOAD_STALL_CHECK_INTERVAL_MS)
                                val active = downloadManager.currentDownloads
                                if (active.isEmpty()) {
                                    tracker.retainActive(emptySet())
                                    break
                                }
                                val activeIds = active.mapTo(HashSet(active.size)) { it.request.id }
                                tracker.retainActive(activeIds)
                                if (!NetworkCoordinator.isOnline) continue
                                for (dl in active) {
                                    if (dl.state != Download.STATE_DOWNLOADING) continue
                                    val stalled = tracker.recordProgress(dl.request.id, dl.bytesDownloaded)
                                    if (stalled) {
                                        val songId = dl.request.id.removePrefix(MERGING_DATA_TYPE.VIDEO)
                                        Logger.w(
                                            "Download",
                                            "Download stalled for ${dl.request.id} at ${dl.bytesDownloaded}/${dl.contentLength} bytes; aborting for session",
                                        )
                                        tracker.clear(dl.request.id)
                                        recordPermanentFailure(songId, "download stalled")
                                        runCatching { downloadManager.removeDownload(dl.request.id) }
                                    }
                                }
                            }
                        } finally {
                            synchronized(stallWatchdogLock) {
                                stallWatchdogJob = null
                            }
                        }
                    }
            }
        }
        ensureStallWatchdogRunning()
        _downloads.value = result
        NetworkCoordinator.registerActiveMediaIdListener { _, newId ->
            coroutineScope.launch {
                deferredEvictions.drain(newId)
            }
        }
        downloadManager.addListener(
            object : DownloadManager.Listener {
                override fun onInitialized(downloadManager: DownloadManager) {
                    if (downloadManager.currentDownloads.isNotEmpty()) {
                        ensureStallWatchdogRunning()
                    }
                }

                override fun onDownloadChanged(
                    downloadManager: DownloadManager,
                    download: Download,
                    finalException: Exception?,
                ) {
                    if (downloadManager.currentDownloads.isNotEmpty()) {
                        ensureStallWatchdogRunning()
                    }
                    val id = download.request.id
                    val isVideo = id.contains(MERGING_DATA_TYPE.VIDEO)
                    val songId = if (isVideo) id.removePrefix(MERGING_DATA_TYPE.VIDEO) else id
                    _downloads.update { map ->
                        val current = map[songId]
                        val updated =
                            if (isVideo) {
                                current?.copy(second = DownloadHandler.Download(download.state))
                                    ?: Pair(null, DownloadHandler.Download(download.state))
                            } else {
                                current?.copy(first = DownloadHandler.Download(download.state))
                                    ?: Pair(DownloadHandler.Download(download.state), null)
                            }
                        map + (songId to updated)
                    }
                    when (download.state) {
                        Download.STATE_COMPLETED -> {
                            clearPermanentFailure(songId)
                            val activeId = NetworkCoordinator.activeMediaId
                            val evicted = deferredEvictions.evictOrDefer(id, activeId)
                            if (!evicted) {
                                Logger.d("Download", "Deferred playerCache removal for actively playing track $id")
                            }
                            deferredEvictions.drain(activeId)
                        }
                        Download.STATE_FAILED -> {
                            if (finalException is UnrecoverableDownloadException) {
                                recordPermanentFailure(songId, finalException.reason)
                                downloadManager.removeDownload(id)
                                if (!finalException.isLiveStream) {
                                    coroutineScope.launch {
                                        runCatching { songRepository.updateUnavailable(songId, true) }
                                    }
                                }
                            } else {
                                val failureReason = finalException?.message ?: "download failed"
                                recordPermanentFailure(songId, failureReason)
                                downloadManager.removeDownload(id)
                                Logger.e("Download", "Download failed after retries for $id: $failureReason")
                            }
                        }
                        else -> Unit
                    }
                }

                override fun onDownloadRemoved(
                    downloadManager: DownloadManager,
                    download: Download,
                ) {
                    val id = download.request.id
                    val isVideo = id.contains(MERGING_DATA_TYPE.VIDEO)
                    val songId = if (isVideo) id.removePrefix(MERGING_DATA_TYPE.VIDEO) else id
                    _downloads.update { map ->
                        val current = map[songId] ?: return@update map
                        val remaining = if (isVideo) current.copy(second = null) else current.copy(first = null)
                        if (remaining.first == null && remaining.second == null) {
                            map - songId
                        } else {
                            map + (songId to remaining)
                        }
                    }
                }
            },
        )
    }
}