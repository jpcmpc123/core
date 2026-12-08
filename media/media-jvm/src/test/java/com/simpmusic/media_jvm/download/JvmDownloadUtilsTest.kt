package com.simpmusic.media_jvm.download

import com.maxrave.domain.data.entities.DownloadState
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.model.download.DownloadProgress
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.handler.DownloadHandler
import com.maxrave.domain.notification.DesktopNotificationManager
import com.maxrave.domain.notification.DesktopNotificationPermissionState
import com.maxrave.domain.repository.SongRepository
import com.maxrave.domain.repository.StreamRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

class JvmDownloadUtilsTest {
    private fun stubDataStore(): DataStoreManager =
        Proxy.newProxyInstance(
            DataStoreManager::class.java.classLoader,
            arrayOf(DataStoreManager::class.java),
        ) { _, _, _ -> null } as DataStoreManager

    private fun stubStreamRepo(): StreamRepository =
        Proxy.newProxyInstance(
            StreamRepository::class.java.classLoader,
            arrayOf(StreamRepository::class.java),
        ) { _, _, _ -> null } as StreamRepository

    private fun fakeSongRepo(
        songs: Map<String, SongEntity>,
        recordedStates: MutableMap<String, Int>,
        downloadBehavior: suspend (String) -> List<DownloadProgress>,
    ): SongRepository =
        Proxy.newProxyInstance(
            SongRepository::class.java.classLoader,
            arrayOf(SongRepository::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getSongById" -> {
                    val id = args?.getOrNull(0) as? String
                    flowOf(songs[id])
                }
                "updateDownloadState" -> {
                    val videoId = args?.getOrNull(0) as String
                    val state = args[1] as Int
                    recordedStates[videoId] = state
                    Unit
                }
                "downloadToFile" -> {
                    val videoId = args?.getOrNull(2) as String
                    flow {
                        for (progress in downloadBehavior(videoId)) {
                            emit(progress)
                        }
                    }
                }
                else -> null
            }
        } as SongRepository

    private class RecordingNotificationManager : DesktopNotificationManager {
        val posted = mutableListOf<Triple<String, String, String>>()
        val dismissed = mutableListOf<String>()
        override val permissionState: StateFlow<DesktopNotificationPermissionState> =
            MutableStateFlow(DesktopNotificationPermissionState.NOT_REQUIRED).asStateFlow()
        override val shouldShowPermissionDialog: StateFlow<Boolean> =
            MutableStateFlow(false).asStateFlow()

        override fun initialize() {}

        override fun refreshPermission() {}

        override fun post(
            id: String,
            title: String,
            message: String,
        ) {
            posted += Triple(id, title, message)
        }

        override fun dismiss(id: String) {
            dismissed += id
        }

        override fun dismissPermissionDialog(doNotShowAgain: Boolean) {}

        override fun openNotificationSettings(doNotShowAgain: Boolean) {}
    }

    @Test
    fun downloadTrackPopulatesBothDownloadsAndDownloadTaskAndReleasesBatchOnException() =
        runBlocking {
            val tempDir = Files.createTempDirectory("muzix-jvm-dl-test").toFile()
            try {
                fun testSong(
                    videoId: String,
                    title: String,
                ) = SongEntity(
                    videoId = videoId,
                    albumId = null,
                    albumName = "",
                    artistName = listOf("Artist"),
                    duration = "3:00",
                    durationSeconds = 180,
                    isAvailable = true,
                    isExplicit = false,
                    likeStatus = "",
                    title = title,
                    videoType = "SONG",
                    category = "Music",
                    resultType = "Song",
                )
                val songOk = testSong(videoId = "ok123456789", title = "Good Song")
                val songCrash = testSong(videoId = "bad12345678", title = "Crash Song")
                val states = ConcurrentHashMap<String, Int>()
                val notifications = RecordingNotificationManager()

                val songRepo =
                    fakeSongRepo(
                        songs = mapOf(songOk.videoId to songOk, songCrash.videoId to songCrash),
                        recordedStates = states,
                    ) { videoId ->
                        if (videoId == songOk.videoId) {
                            File(tempDir, "$videoId.webm").writeBytes(byteArrayOf(1, 2, 3))
                            listOf(DownloadProgress(audioDownloadProgress = 1f, isDone = true))
                        } else {
                            throw IllegalStateException("UNPLAYABLE: This video is not available")
                        }
                    }

                val utils =
                    DownloadUtils(
                        dataStoreManager = stubDataStore(),
                        streamRepository = stubStreamRepo(),
                        songRepository = songRepo,
                        desktopNotificationManager = notifications,
                        downloadDirProvider = { tempDir },
                    )

                utils.downloadTrack(songOk.videoId, songOk.title, "")
                assertEquals(DownloadState.STATE_DOWNLOADED, states[songOk.videoId])
                assertEquals(DownloadState.STATE_DOWNLOADED, utils.downloadTask.value[songOk.videoId])
                assertEquals(
                    DownloadHandler.STATE_COMPLETED,
                    utils.downloads.value[songOk.videoId]?.first?.state,
                )
                assertTrue(utils.isFullyDownloaded(songOk.videoId))

                utils.downloadTrack(songCrash.videoId, songCrash.title, "")
                assertEquals(DownloadState.STATE_NOT_DOWNLOADED, states[songCrash.videoId])
                assertEquals(DownloadState.STATE_NOT_DOWNLOADED, utils.downloadTask.value[songCrash.videoId])
                assertEquals(
                    DownloadHandler.STATE_FAILED,
                    utils.downloads.value[songCrash.videoId]?.first?.state,
                )
                assertTrue(songCrash.videoId in utils.permanentFailures.value)
                assertTrue(notifications.dismissed.contains("downloads.active"))
                assertEquals(2, notifications.posted.count { it.first == "downloads.result" })
            } finally {
                tempDir.deleteRecursively()
            }
        }

    @Test
    fun removeDownloadHandlesMissingDirectoryWithoutThrowing() {
        val missingDir = File(System.getProperty("java.io.tmpdir"), "muzix-nonexistent-${System.nanoTime()}")
        assertFalse(missingDir.exists())
        val notifications = RecordingNotificationManager()
        val states = ConcurrentHashMap<String, Int>()
        val utils =
            DownloadUtils(
                dataStoreManager = stubDataStore(),
                streamRepository = stubStreamRepo(),
                songRepository = fakeSongRepo(emptyMap(), states) { emptyList() },
                desktopNotificationManager = notifications,
                downloadDirProvider = { missingDir },
            )
        utils.removeDownload("abc12345678")
        utils.removeAllDownloads()
        assertNull(utils.downloads.value["abc12345678"])
    }
}
