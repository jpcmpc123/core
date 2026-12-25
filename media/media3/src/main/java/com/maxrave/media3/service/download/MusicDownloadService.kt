package com.maxrave.media3.service.download

import android.app.Notification
import android.content.Context
import androidx.media3.common.util.NotificationUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadNotificationHelper
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.PlatformScheduler
import androidx.media3.exoplayer.scheduler.Scheduler
import com.maxrave.common.MERGING_DATA_TYPE
import com.maxrave.media3.R
import com.maxrave.domain.mediaservice.handler.DownloadHandler
import com.maxrave.logger.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject

@UnstableApi
internal class MusicDownloadService :
    DownloadService(
        NOTIFICATION_ID,
        1000L,
        CHANNEL_ID,
        R.string.download,
        0,
    ) {
    private val downloadUtil: DownloadHandler by inject<DownloadHandler>()

    override fun getDownloadManager() = (downloadUtil as DownloadUtils).downloadManager

    override fun getScheduler(): Scheduler = PlatformScheduler(this, JOB_ID)

    override fun onTimeout(startId: Int) {
        // A dataSync foreground service gets this when it outlives the system's
        // runtime budget (API 34+). The service must stop itself promptly; left
        // unanswered, the system stops it ungracefully. Queued downloads live in
        // the DownloadManager's database and resume on the next start.
        val manager = downloadManager
        val active = manager.currentDownloads
        val firstSummary =
            active.firstOrNull()?.let {
                " first=${it.request.id}(state=${it.state},bytes=${it.bytesDownloaded}/${it.contentLength})"
            }.orEmpty()
        Logger.w("Download", "Download service timed out (startId=$startId, active=${active.size}$firstSummary); stopping")
        super.onTimeout(startId)
        stopSelf()
    }

    override fun getForegroundNotification(
        downloads: MutableList<Download>,
        notMetRequirements: Int,
    ): Notification =
        (downloadUtil as DownloadUtils).downloadNotificationHelper.buildProgressNotification(
            this,
            R.drawable.mono,
            null,
            if (downloads.size == 1) {
                Util.fromUtf8Bytes(downloads[0].request.data)
            } else {
                resources.getQuantityString(R.plurals.n_song, downloads.size, downloads.size)
            },
            downloads,
            notMetRequirements,
        )

    class TerminalStateNotificationHelper(
        private val context: Context,
        private val notificationHelper: DownloadNotificationHelper,
        private val summaryNotificationId: Int,
        private val scope: CoroutineScope,
        private val isSmartDownload: suspend (videoId: String) -> Boolean,
    ) : DownloadManager.Listener {
        private val batchDispatcher = Dispatchers.IO.limitedParallelism(1)
        private var batchCompleted = 0
        private var batchFailed = 0
        private var lastTitle = ""

        override fun onDownloadChanged(
            downloadManager: DownloadManager,
            download: Download,
            finalException: Exception?,
        ) {
            if (download.state != Download.STATE_FAILED && download.state != Download.STATE_COMPLETED) return
            val videoId = download.request.id.removePrefix(MERGING_DATA_TYPE.VIDEO)
            val title = Util.fromUtf8Bytes(download.request.data)
            val succeeded = download.state == Download.STATE_COMPLETED
            scope.launch(batchDispatcher) {
                val isSmart =
                    try {
                        isSmartDownload(videoId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logger.e("Download", "Smart download check failed for ${download.request.id}", e)
                        false
                    }
                if (isSmart) return@launch
                if (succeeded) {
                    batchCompleted++
                } else {
                    batchFailed++
                }
                if (title.isNotBlank()) {
                    lastTitle = title
                }
            }
        }

        override fun onIdle(downloadManager: DownloadManager) {
            scope.launch(batchDispatcher) {
                val completed = batchCompleted
                val failed = batchFailed
                val title = lastTitle
                if (completed == 0 && failed == 0) return@launch
                batchCompleted = 0
                batchFailed = 0
                lastTitle = ""
                withContext(Dispatchers.Main) {
                    postConsolidatedNotification(completed, failed, title)
                }
            }
        }

        private fun postConsolidatedNotification(
            completed: Int,
            failed: Int,
            singleTitle: String,
        ) {
            val total = completed + failed
            if (total == 1) {
                if (completed == 1) {
                    val notification =
                        notificationHelper.buildDownloadCompletedNotification(
                            context,
                            R.drawable.baseline_downloaded,
                            null,
                            singleTitle.ifBlank { null },
                        )
                    NotificationUtil.setNotification(context, summaryNotificationId, notification)
                } else {
                    val notification =
                        notificationHelper.buildDownloadFailedNotification(
                            context,
                            R.drawable.baseline_error_outline_24,
                            null,
                            singleTitle.ifBlank { null },
                        )
                    NotificationUtil.setNotification(context, summaryNotificationId, notification)
                }
                return
            }

            val summaryText =
                when {
                    failed == 0 -> context.getString(R.string.download_batch_completed_summary, completed)
                    completed == 0 -> context.getString(R.string.download_batch_failed_summary, failed)
                    else -> context.getString(R.string.download_batch_partial_summary, completed, failed)
                }
            val notification =
                if (completed > 0) {
                    notificationHelper.buildDownloadCompletedNotification(
                        context,
                        R.drawable.baseline_downloaded,
                        null,
                        summaryText,
                    )
                } else {
                    notificationHelper.buildDownloadFailedNotification(
                        context,
                        R.drawable.baseline_error_outline_24,
                        null,
                        summaryText,
                    )
                }
            NotificationUtil.setNotification(context, summaryNotificationId, notification)
        }
    }

    companion object {
        const val CHANNEL_ID = "download"
        const val NOTIFICATION_ID = 1000
        const val JOB_ID = 1000
    }
}