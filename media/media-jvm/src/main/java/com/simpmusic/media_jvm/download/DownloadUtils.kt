package com.simpmusic.media_jvm.download

import com.maxrave.common.MERGING_DATA_TYPE
import com.maxrave.domain.data.entities.DownloadState
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.handler.DownloadHandler
import com.maxrave.domain.notification.DesktopNotificationManager
import com.maxrave.domain.repository.SongRepository
import com.maxrave.domain.repository.StreamRepository
import com.maxrave.domain.utils.isLive
import com.maxrave.domain.utils.toTrack
import com.maxrave.logger.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "DownloadUtils"
private const val MAX_CONCURRENT_DESKTOP_DOWNLOADS = 2

// Not localised: this module sits below the UI layer and has no access to compose resources.
private const val DOWNLOAD_STARTED_TITLE = "Downloading"
private const val DOWNLOAD_FINISHED_TITLE = "Download complete"
private const val DOWNLOAD_FAILED_TITLE = "Download failed"
private const val ACTIVE_DOWNLOAD_NOTIFICATION_ID = "downloads.active"
private const val DOWNLOAD_RESULT_NOTIFICATION_ID = "downloads.result"

internal class DownloadUtils(
    private val dataStoreManager: DataStoreManager,
    private val streamRepository: StreamRepository,
    private val songRepository: SongRepository,
    private val desktopNotificationManager: DesktopNotificationManager,
    private val downloadDirProvider: () -> File = { File(getDownloadPath()) },
) : DownloadHandler {
    private val coroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val downloadSemaphore = Semaphore(MAX_CONCURRENT_DESKTOP_DOWNLOADS)
    private val activeJobs = ConcurrentHashMap<String, Job>()

    private val _downloads = MutableStateFlow<Map<String, Pair<DownloadHandler.Download?, DownloadHandler.Download?>>>(emptyMap())
    override val downloads: StateFlow<Map<String, Pair<DownloadHandler.Download?, DownloadHandler.Download?>>> =
        _downloads.asStateFlow()

    private val _downloadTask = MutableStateFlow<Map<String, Int>>(emptyMap())
    override val downloadTask: StateFlow<Map<String, Int>> = _downloadTask.asStateFlow()

    private val _permanentFailures = MutableStateFlow<Map<String, String>>(emptyMap())
    override val permanentFailures: StateFlow<Map<String, String>> = _permanentFailures.asStateFlow()

    override fun clearPermanentFailure(videoId: String) {
        _permanentFailures.update { current ->
            if (videoId in current) current - videoId else current
        }
    }

    override fun isFullyDownloaded(videoId: String): Boolean {
        val dir = downloadDirProvider()
        if (!dir.exists()) return false
        val candidates =
            listOf(
                File(dir, "$videoId.webm"),
                File(dir, "$videoId.mp3"),
                File(dir, "$videoId-simpmusic.mp3"),
                File(dir, "$videoId-SimpMusic.mp4"),
            )
        return candidates.any { it.isFile && it.length() > 0L }
    }

    /** Publishes [state] for [videoId] across both [_downloadTask] and [_downloads]. */
    private fun publishDownloadState(
        videoId: String,
        taskState: Int?,
        handlerState: Int?,
    ) {
        _downloadTask.update { current ->
            if (taskState == null) current - videoId else current + (videoId to taskState)
        }
        _downloads.update { current ->
            if (handlerState == null) {
                current - videoId
            } else {
                current + (videoId to (DownloadHandler.Download(handlerState) to null))
            }
        }
    }

    val downloadingVideoIds = MutableStateFlow<MutableSet<String>>(mutableSetOf())

    override suspend fun downloadTrack(
        videoId: String,
        title: String,
        thumbnail: String,
    ) {
        clearPermanentFailure(videoId)
        val song = songRepository.getSongById(videoId).lastOrNull()
        if (song?.isLive == true) {
            Logger.i(TAG, "$videoId is a live stream, not downloading")
            recordPermanentFailure(videoId, "live stream")
            songRepository.updateDownloadState(videoId, DownloadState.STATE_NOT_DOWNLOADED)
            publishDownloadState(videoId, null, null)
            return
        }
        if (song?.isUnavailable == true) {
            Logger.i(TAG, "$videoId is unavailable, not downloading")
            recordPermanentFailure(videoId, "unavailable")
            songRepository.updateDownloadState(videoId, DownloadState.STATE_NOT_DOWNLOADED)
            publishDownloadState(videoId, null, null)
            return
        }
        if (isFullyDownloaded(videoId)) {
            songRepository.updateDownloadState(videoId, DownloadState.STATE_DOWNLOADED)
            publishDownloadState(videoId, DownloadState.STATE_DOWNLOADED, DownloadHandler.STATE_COMPLETED)
            return
        }
        if (song == null) return

        val downloadDir = downloadDirProvider()
        if (!downloadDir.exists()) {
            downloadDir.mkdirs()
        }

        songRepository.updateDownloadState(videoId, DownloadState.STATE_PREPARING)
        publishDownloadState(videoId, DownloadState.STATE_PREPARING, DownloadHandler.STATE_QUEUED)
        onDownloadStarted(videoId, title)

        var succeeded = false
        var terminalHandled = false
        try {
            downloadSemaphore.withPermit {
                coroutineScope {
                    val currentJob = coroutineContext[Job]
                    if (currentJob != null) {
                        activeJobs[videoId] = currentJob
                    }
                    songRepository.updateDownloadState(videoId, DownloadState.STATE_DOWNLOADING)
                    publishDownloadState(videoId, DownloadState.STATE_DOWNLOADING, DownloadHandler.STATE_DOWNLOADING)
                    downloadingVideoIds.update { it.toMutableSet().apply { add(videoId) } }

                    val targetBasePath = File(downloadDir, videoId).absolutePath
                    songRepository
                        .downloadToFile(
                            song.toTrack(),
                            path = targetBasePath,
                            videoId = videoId,
                            isVideo = false,
                        ).collect { state ->
                            if (state.isError) {
                                terminalHandled = true
                                succeeded = false
                                val errMsg = state.errorMessage.orEmpty()
                                if (isPermanentFailureMessage(errMsg)) {
                                    recordPermanentFailure(videoId, errMsg.ifBlank { "unavailable" })
                                    if (!errMsg.contains("live stream", ignoreCase = true)) {
                                        runCatching { songRepository.updateUnavailable(videoId, true) }
                                    }
                                }
                                songRepository.updateDownloadState(videoId, DownloadState.STATE_NOT_DOWNLOADED)
                                publishDownloadState(videoId, DownloadState.STATE_NOT_DOWNLOADED, DownloadHandler.STATE_FAILED)
                            } else if (state.isDone && !terminalHandled) {
                                terminalHandled = true
                                succeeded = true
                                clearPermanentFailure(videoId)
                                songRepository.updateDownloadState(videoId, DownloadState.STATE_DOWNLOADED)
                                publishDownloadState(videoId, DownloadState.STATE_DOWNLOADED, DownloadHandler.STATE_COMPLETED)
                            }
                        }
                }
            }
        } catch (e: CancellationException) {
            if (!terminalHandled) {
                songRepository.updateDownloadState(videoId, DownloadState.STATE_NOT_DOWNLOADED)
                publishDownloadState(videoId, null, null)
            }
            throw e
        } catch (e: Exception) {
            Logger.e(TAG, "Desktop download failed for $videoId: ${e.message}", e)
            if (!terminalHandled) {
                val msg = e.message.orEmpty()
                if (isPermanentFailureMessage(msg)) {
                    recordPermanentFailure(videoId, msg.ifBlank { "unavailable" })
                    if (!msg.contains("live stream", ignoreCase = true)) {
                        runCatching { songRepository.updateUnavailable(videoId, true) }
                    }
                }
                songRepository.updateDownloadState(videoId, DownloadState.STATE_NOT_DOWNLOADED)
                publishDownloadState(videoId, DownloadState.STATE_NOT_DOWNLOADED, DownloadHandler.STATE_FAILED)
            }
        } finally {
            activeJobs.remove(videoId)
            downloadingVideoIds.update { it.toMutableSet().apply { remove(videoId) } }
            onDownloadFinished(videoId, title, succeeded = succeeded)
        }
    }

    private fun isPermanentFailureMessage(msg: String): Boolean {
        val lower = msg.lowercase()
        return lower.contains("live stream") ||
            lower.contains("unplayable") ||
            lower.contains("not available") ||
            lower.contains("não está disponível") ||
            lower.contains("refused") ||
            lower.contains("private video")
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

    // ===== Desktop download notifications =====

    private val batchLock = Any()
    private val activeDownloads = mutableSetOf<String>()
    private var batchCompleted = 0
    private var batchFailed = 0
    private var batchTotal = 0
    private var lastSongTitle = ""

    private fun onDownloadStarted(
        videoId: String,
        songTitle: String,
    ) = synchronized(batchLock) {
        val wasIdle = activeDownloads.isEmpty()
        activeDownloads += videoId
        Logger.d(TAG, "Download started: $videoId (active=${activeDownloads.size}, batchOpening=$wasIdle)")
        if (wasIdle) {
            batchCompleted = 0
            batchFailed = 0
            batchTotal = 0
            lastSongTitle = songTitle
            desktopNotificationManager.post(
                id = ACTIVE_DOWNLOAD_NOTIFICATION_ID,
                title = DOWNLOAD_STARTED_TITLE,
                message = songTitle,
            )
        }
        batchTotal++
    }

    private fun onDownloadFinished(
        videoId: String,
        songTitle: String,
        succeeded: Boolean,
    ) = synchronized(batchLock) {
        if (!activeDownloads.remove(videoId)) return@synchronized
        lastSongTitle = songTitle
        if (succeeded) batchCompleted++ else batchFailed++
        if (activeDownloads.isEmpty()) {
            desktopNotificationManager.dismiss(ACTIVE_DOWNLOAD_NOTIFICATION_ID)
            val summary =
                when {
                    batchTotal == 1 -> lastSongTitle
                    batchCompleted == 0 -> "$batchFailed failed"
                    batchFailed == 0 -> "$batchCompleted songs downloaded"
                    else -> "$batchCompleted downloaded, $batchFailed failed"
                }
            desktopNotificationManager.post(
                id = DOWNLOAD_RESULT_NOTIFICATION_ID,
                title = if (batchCompleted == 0) DOWNLOAD_FAILED_TITLE else DOWNLOAD_FINISHED_TITLE,
                message = summary,
            )
        }
    }

    override fun removeDownload(videoId: String) {
        activeJobs.remove(videoId)?.cancel()
        clearPermanentFailure(videoId)
        val dir = downloadDirProvider()
        dir
            .listFiles()
            .orEmpty()
            .filter { file ->
                val name = file.name
                name.startsWith("$videoId.") ||
                    name.startsWith("$videoId-") ||
                    name.startsWith("${MERGING_DATA_TYPE.VIDEO}$videoId") ||
                    name.startsWith("temp_chunks_$videoId")
            }.forEach { file ->
                if (file.isDirectory) file.deleteRecursively() else file.delete()
            }
        publishDownloadState(videoId, null, null)
        downloadingVideoIds.update { it.toMutableSet().apply { remove(videoId) } }
        coroutineScope.launch {
            songRepository.updateDownloadState(
                videoId,
                DownloadState.STATE_NOT_DOWNLOADED,
            )
        }
    }

    override fun removeAllDownloads() {
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        _permanentFailures.value = emptyMap()
        _downloads.value = emptyMap()
        _downloadTask.value = emptyMap()
        downloadingVideoIds.value = mutableSetOf()
        val dir = downloadDirProvider()
        dir
            .listFiles()
            .orEmpty()
            .forEach { file ->
                val videoId = file.name.substringBefore('.').substringBefore('-').removePrefix(MERGING_DATA_TYPE.VIDEO)
                if (file.isDirectory) file.deleteRecursively() else file.delete()
                if (videoId.isNotBlank() && !videoId.startsWith("temp_chunks_")) {
                    coroutineScope.launch {
                        songRepository.updateDownloadState(
                            videoId,
                            DownloadState.STATE_NOT_DOWNLOADED,
                        )
                    }
                }
            }
    }
}

fun getDownloadPath(): String = System.getProperty("user.home") + File.separator + ".simpmusic" + File.separator + "downloads"
