package com.maxrave.data.repository

import com.maxrave.common.MERGING_DATA_TYPE
import com.maxrave.common.NetworkCoordinator
import com.maxrave.common.QUALITY
import kotlinx.coroutines.flow.map
import com.maxrave.data.db.datasource.LocalDataSource
import com.maxrave.data.extension.getFullDataFromDB
import com.maxrave.data.mapping.toListTrack
import com.maxrave.data.mapping.toYouTubeComment
import com.maxrave.data.mapping.toYouTubeCommentsPage
import com.maxrave.data.mapping.toSongItemForDownload
import com.maxrave.data.mapping.toWatchEndpoint
import com.maxrave.domain.data.entities.QueueEntity
import com.maxrave.domain.data.entities.DownloadState
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.entities.SongInfoEntity
import com.maxrave.domain.data.entities.analytics.query.SongPlaySample
import com.maxrave.domain.data.model.browse.album.Track
import com.maxrave.domain.data.model.comments.YouTubeComment
import com.maxrave.domain.data.model.comments.YouTubeCommentsPage
import com.maxrave.domain.data.model.download.DownloadProgress
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint
import com.maxrave.domain.extension.now
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.manager.DataStoreManager.Values.FALSE
import com.maxrave.domain.manager.DataStoreManager.Values.TRUE
import com.maxrave.domain.mediaservice.handler.DownloadHandler
import com.maxrave.domain.mediaservice.handler.MediaPlayerHandler
import com.maxrave.domain.repository.SongRepository
import com.maxrave.domain.utils.MusicVideoType
import com.maxrave.domain.utils.Resource
import com.maxrave.domain.utils.YouTubeLikeStatus
import com.maxrave.domain.utils.isLive
import com.maxrave.domain.utils.isRadioQueueId
import com.maxrave.kotlinytmusicscraper.YouTube
import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.WatchEndpoint
import com.maxrave.kotlinytmusicscraper.models.response.LikeStatus
import com.maxrave.kotlinytmusicscraper.pages.NextPage
import com.maxrave.kotlinytmusicscraper.parser.getPlaylistContinuation
import com.maxrave.logger.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.toInstant
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.koin.mp.KoinPlatform.getKoin
import kotlin.math.pow
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

private const val TAG = "SongRepositoryImpl"
private const val COMMENTS_TAG = "Comments"
private const val SONG_INFO_CIRCUIT_TTL_MS = 30_000L
private const val SONG_INFO_NEGATIVE_CACHE_TTL_MS = 15 * 60 * 1000L
private const val SONG_INFO_NEGATIVE_CACHE_MAX = 128

internal class SongInfoHealthGuard(
    private val circuitTtlMs: Long = SONG_INFO_CIRCUIT_TTL_MS,
    private val negativeCacheTtlMs: Long = SONG_INFO_NEGATIVE_CACHE_TTL_MS,
    private val maxNegativeEntries: Int = SONG_INFO_NEGATIVE_CACHE_MAX,
) {
    private val lock = Any()
    private var consecutiveTimeouts: Int = 0
    private var circuitOpenUntilMs: Long = 0L
    private val negativeCacheUntilMs = LinkedHashMap<String, Long>()

    fun isCircuitOpen(nowMs: Long): Boolean =
        synchronized(lock) { nowMs < circuitOpenUntilMs }

    fun isTrackNegativelyCached(
        videoId: String,
        nowMs: Long,
    ): Boolean {
        if (videoId.isBlank()) return false
        return synchronized(lock) {
            val until = negativeCacheUntilMs[videoId] ?: return false
            if (nowMs < until) {
                true
            } else {
                negativeCacheUntilMs.remove(videoId)
                false
            }
        }
    }

    fun recordSuccess(videoId: String) {
        synchronized(lock) {
            consecutiveTimeouts = 0
            circuitOpenUntilMs = 0L
            negativeCacheUntilMs.remove(videoId)
        }
    }

    fun recordFailure(
        videoId: String,
        isOfflineOrDns: Boolean,
        isTransient: Boolean,
        recordedOfficialDns: Boolean,
        nowMs: Long,
    ) {
        synchronized(lock) {
            if (isOfflineOrDns) {
                if (recordedOfficialDns) {
                    circuitOpenUntilMs = maxOf(circuitOpenUntilMs, nowMs + circuitTtlMs)
                }
                return
            }
            if (isTransient) {
                val count = ++consecutiveTimeouts
                if (count >= 2) {
                    consecutiveTimeouts = 0
                    circuitOpenUntilMs = maxOf(circuitOpenUntilMs, nowMs + circuitTtlMs)
                }
            }
            if (videoId.isNotBlank()) {
                negativeCacheUntilMs.remove(videoId)
                negativeCacheUntilMs[videoId] = nowMs + negativeCacheTtlMs
                while (negativeCacheUntilMs.size > maxNegativeEntries) {
                    val eldest = negativeCacheUntilMs.keys.firstOrNull() ?: break
                    negativeCacheUntilMs.remove(eldest)
                }
            }
        }
    }

    /** Clears circuit breaker and all negative entries when network is restored or switched. */
    fun onNetworkRestoredOrSwitched() {
        synchronized(lock) {
            consecutiveTimeouts = 0
            circuitOpenUntilMs = 0L
            negativeCacheUntilMs.clear()
        }
    }
}

internal class SongRepositoryImpl(
    private val dataStoreManager: DataStoreManager,
    private val localDataSource: LocalDataSource,
    private val youTube: YouTube,
) : SongRepository {
    private val songInfoHealthGuard = SongInfoHealthGuard()
    private val songInfoSemaphore = kotlinx.coroutines.sync.Semaphore(2)
    private val songInfoInFlightMutex = kotlinx.coroutines.sync.Mutex()
    private val songInfoInFlight = HashMap<String, kotlinx.coroutines.CompletableDeferred<SongInfoEntity?>>()

    init {
        NetworkCoordinator.registerNetworkListener { online, switched ->
            if (online || switched) {
                songInfoHealthGuard.onNetworkRestoredOrSwitched()
            }
        }
    }
    override fun getAllSongs(limit: Int): Flow<List<SongEntity>> =
        flow {
            emit(localDataSource.getAllSongs(limit))
        }.flowOn(Dispatchers.IO)

    override suspend fun setInLibrary(
        videoId: String,
        inLibrary: LocalDateTime,
    ) = withContext(Dispatchers.IO) { localDataSource.setInLibrary(videoId, inLibrary) }

    override fun getSongsByListVideoId(listVideoId: List<String>): Flow<List<SongEntity>> =
        flow {
            // SQLite's `WHERE videoId IN (:list)` does NOT preserve the input list order
            // (it returns rows in table/rowid order). Album tracks, local playlist items,
            // and queue snapshots all rely on caller-defined order, so we restore it here.
            val songs = localDataSource.getSongByListVideoIdFull(listVideoId)
            val byId = songs.associateBy { it.videoId }
            emit(listVideoId.mapNotNull { byId[it] })
        }.flowOn(Dispatchers.IO)

    override fun getSongsByListVideoIdAsFlow(listVideoId: List<String>): Flow<List<SongEntity>> =
        localDataSource
            .getSongByListVideoIdAsFlow(listVideoId)
            .map { songs ->
                val byId = songs.associateBy { it.videoId }
                listVideoId.mapNotNull { byId[it] }
            }.flowOn(Dispatchers.IO)

    override fun getSongsByAlbumId(albumId: String): Flow<List<SongEntity>> =
        flow {
            emit(localDataSource.getSongsByAlbumId(albumId))
        }.flowOn(Dispatchers.IO)

    override fun getDownloadedSongs(): Flow<List<SongEntity>?> =
        flow {
            emit(
                getFullDataFromDB { limit, offset ->
                    localDataSource.getDownloadedSongs(limit, offset)
                },
            )
        }.flowOn(Dispatchers.IO)

    override fun getDownloadingSongs(): Flow<List<SongEntity>?> =
        flow {
            emit(
                getFullDataFromDB { limit, offset ->
                    localDataSource.getDownloadingSongs(limit, offset)
                },
            )
        }.flowOn(Dispatchers.IO)

    override fun getPreparingSongs(): Flow<List<SongEntity>> =
        flow {
            emit(
                getFullDataFromDB { limit, offset ->
                    localDataSource.getPreparingSongs(limit, offset)
                },
            )
        }.flowOn(Dispatchers.IO)

    override fun getDownloadedVideoIdListFromListVideoIdAsFlow(listVideoId: List<String>) =
        localDataSource.getDownloadedVideoIdListFromListVideoIdAsFlow(listVideoId)

    override fun getLikedSongs(): Flow<List<SongEntity>> =
        flow {
            emit(
                getFullDataFromDB { limit, offset ->
                    localDataSource.getLikedSongs(limit, offset)
                },
            )
        }.flowOn(Dispatchers.IO)

    override suspend fun downloadAllLikedSongs(): Int =
        withContext(Dispatchers.IO) {
            val pending =
                getFullDataFromDB { limit, offset ->
                    localDataSource.getLikedSongs(limit, offset)
                }.filter { it.downloadState != DownloadState.STATE_DOWNLOADED }
            Logger.d(TAG, "Auto-download: queueing ${pending.size} liked songs")
            pending.forEach { song ->
                downloadHandler.downloadTrack(song.videoId, song.title, song.thumbnails.orEmpty())
            }
            pending.size
        }

    override suspend fun runSmartDownloads(count: Int): Int =
        withContext(Dispatchers.IO) {
            val mark = SongEntity.SMART_DOWNLOAD
            var queued = 0
            try {
                // Marks on songs that are no longer downloaded, or that the user now keeps (liked while
                // liked songs are auto-downloaded), come off first, so neither counts toward the limit
                // nor gets removed below. Album and playlist download states are not asked: opening an
                // album whose tracks are all downloaded marks it downloaded, which would claim songs
                // the user never claimed.
                localDataSource.clearCategoryFromNotDownloaded(mark)
                if (dataStoreManager.autoDownloadLikedSongs.first() == TRUE) localDataSource.clearCategoryFromLiked(mark)

                val nowTime = now()
                val since = LocalDateTime(nowTime.date.minus(SMART_DOWNLOADS_WINDOW_DAYS, DateTimeUnit.DAY), nowTime.time)
                val top = mutableListOf<SongEntity>()
                for (videoId in rankBySmartDownloadScore(localDataSource.getSongPlaysSince(since), nowTime)) {
                    if (top.size >= count) break
                    val song = localDataSource.getSong(videoId) ?: continue
                    // Only what YouTube confirms is a song: videos, podcasts, live streams and rows of
                    // unknown type stay out.
                    if (!MusicVideoType.isAudio(song.videoType) || song.isLive) continue
                    // Downloaded or downloading without the mark: the user downloaded it themselves.
                    if (song.downloadState != DownloadState.STATE_NOT_DOWNLOADED && song.category != mark) continue
                    top += song
                }

                top.filter { it.downloadState == DownloadState.STATE_NOT_DOWNLOADED }.forEach { song ->
                    // No row updated means the song was deleted meanwhile, and its file would belong to no row.
                    if (localDataSource.updateSongCategory(song.videoId, mark) > 0) {
                        downloadHandler.downloadTrack(song.videoId, song.title, song.thumbnails.orEmpty())
                        queued++
                    }
                }

                // FIFO: the oldest marked download goes first, but never one still in today's top.
                val keep = top.mapTo(HashSet()) { it.videoId }
                val marked = localDataSource.getSongsByCategory(mark)
                var removed = 0
                for (song in marked) {
                    if (marked.size - removed <= count) break
                    if (song.videoId in keep) continue
                    // File first, mark second: if the process dies in between, the next pass finds the
                    // mark on a song that is no longer downloaded and clears it.
                    downloadHandler.removeDownload(song.videoId)
                    localDataSource.updateSongCategory(song.videoId, null)
                    removed++
                }
                Logger.i(TAG, "Smart downloads: ${top.size} kept, $queued queued, $removed removed")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A service start refused because the app went to the background, or a database error,
                // ends the pass here instead of crashing the app; the rest waits for the next pass.
                Logger.e(TAG, "Smart downloads stopped after $queued queued", e)
            }
            queued
        }

    override suspend fun clearSmartDownloads() {
        withContext(Dispatchers.IO) {
            val mark = SongEntity.SMART_DOWNLOAD
            try {
                // Songs the user now keeps only lose the mark; every other marked song is removed.
                if (dataStoreManager.autoDownloadLikedSongs.first() == TRUE) localDataSource.clearCategoryFromLiked(mark)
                val marked = localDataSource.getSongsByCategory(mark)
                marked.forEach { song ->
                    downloadHandler.removeDownload(song.videoId)
                    localDataSource.updateSongCategory(song.videoId, null)
                }
                Logger.i(TAG, "Smart downloads off: ${marked.size} removed")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(TAG, "Smart downloads clear stopped", e)
            }
        }
    }

    /**
     * The order below is the whole feature.
     *
     * A song is orphaned only once nothing points at it, so every cached container has to go first —
     * sweeping songs on their own found zero to delete, because eleven thousand of them were held
     * alive by playlists nobody prunes. Artists lead so the two tables keyed on `channelId` can be
     * measured against what is still followed; podcasts, albums and playlists follow; songs last,
     * then the satellite rows that were already orphaned before any of this ran.
     */
    override suspend fun clearHistoryAndOrphanedSongs(): Int =
        withContext(Dispatchers.IO) {
            persistLiveQueueBeforeSweep()
            localDataSource.deleteAllPlaybackEvents()
            val artists = localDataSource.deleteUnfollowedArtists()
            val notifications = localDataSource.deleteNotificationsOfUnfollowedArtists()
            val artistReleases = localDataSource.deleteFollowedArtistReleasesOfUnfollowedArtists()
            val artistMotion = localDataSource.deleteOrphanedArtistMotion()
            val podcasts = localDataSource.deleteUnfavoritedPodcasts()
            val albums = localDataSource.deleteUnreferencedAlbums()
            val playlists = localDataSource.deleteUnreferencedPlaylists()
            val orphans = localDataSource.getOrphanedSongIds()
            val removed = localDataSource.deleteSongsAndRelatedData(orphans)
            val satellites = localDataSource.deleteStaleSongSatellites()
            Logger.d(
                TAG,
                "Clear history: removed $removed of ${orphans.size} candidate songs, " +
                    "$artists artists, $notifications notifications, $artistReleases artist releases, " +
                    "$artistMotion artist motion rows, " +
                    "$podcasts podcasts, $albums albums, $playlists playlists, $satellites stale rows",
            )
            // Last, and outside every statement above: SQLite refuses VACUUM inside a transaction.
            // Without it the file stays fragmented and less space comes back than the user expects.
            // The checkpoint first folds the WAL — which every delete above just filled — back into
            // the main file, so VACUUM actually has those pages to reclaim.
            //
            // Failure here is not failure of the operation: every delete has already committed, so
            // letting it throw would show an error toast for work that actually succeeded. It only
            // costs some disk space, and the next run reclaims it.
            runCatching {
                localDataSource.checkpoint()
                localDataSource.vacuum()
            }.onFailure { Logger.e(TAG, "VACUUM after clearing history failed: ${it.message}") }
            removed
        }

    /**
     * Write whatever is playing right now into the `queue` table, so the sweep cannot delete it.
     *
     * The sweep spares songs found in `queue.listTrack`, but that table is only written on pause,
     * on track change, and on exit — and only when the user has "save recent song and queue" on.
     * Two ways that loses the current session: with the setting off the table is empty, and even
     * with it on, the endless queue keeps appending tracks that no save has caught up with yet.
     * Either way the song playing through the speakers looks orphaned and goes.
     *
     * Deliberately ignores that setting: this is not "remember my queue for next launch", it is
     * "do not delete what is on screen". Writing nothing when the queue is empty matters too —
     * overwriting a previously saved queue with an empty one would strip the protection instead of
     * adding it.
     */
    private suspend fun persistLiveQueueBeforeSweep() {
        val liveQueue = mediaPlayerHandler.queueData.value?.data?.listTracks.orEmpty()
        if (liveQueue.isEmpty()) return
        Logger.d(TAG, "Clear history: pinning ${liveQueue.size} queued tracks before the sweep")
        localDataSource.recoverQueue(QueueEntity(listTrack = liveQueue))
    }

    override fun getCanvasSong(max: Int): Flow<List<SongEntity>> =
        flow {
            emit(localDataSource.getCanvasSong(max))
        }.flowOn(Dispatchers.IO)

    override fun getSongById(id: String): Flow<SongEntity?> =
        flow {
            emit(localDataSource.getSong(id))
        }.flowOn(Dispatchers.IO)

    override fun getSongAsFlow(id: String) = localDataSource.getSongAsFlow(id)

    override fun getLikedSongsByArtist(channelId: String): Flow<List<SongEntity>> = localDataSource.getLikedSongsByArtist(channelId)

    override fun insertSong(songEntity: SongEntity): Flow<Long> = flow<Long> { emit(localDataSource.insertSong(songEntity)) }.flowOn(Dispatchers.IO)

    override suspend fun insertSongs(songs: List<SongEntity>) {
        if (songs.isEmpty()) return
        withContext(Dispatchers.IO) {
            for (chunk in songs.chunked(150)) {
                localDataSource.insertSongs(chunk)
                kotlinx.coroutines.yield()
            }
        }
    }

    override fun updateThumbnailsSongEntity(
        thumbnail: String,
        videoId: String,
    ): Flow<Int> = flow { emit(localDataSource.updateThumbnailsSongEntity(thumbnail, videoId)) }.flowOn(Dispatchers.IO)

    override fun updateVideoTypeSongEntity(
        videoType: String,
        videoId: String,
    ): Flow<Int> = flow { emit(localDataSource.updateVideoTypeSongEntity(videoType, videoId)) }.flowOn(Dispatchers.IO)

    override suspend fun updateListenCount(videoId: String) =
        withContext(Dispatchers.IO) {
            localDataSource.updateListenCount(videoId)
        }

    override suspend fun resetTotalPlayTime(videoId: String) =
        withContext(Dispatchers.IO) {
            localDataSource.resetTotalPlayTime(videoId)
        }

    /**
     * Resolved lazily rather than taken in the constructor: the download handler is implemented in
     * the platform media modules, and pulling it in at construction time would make this repository
     * depend on them being built first.
     */
    private val downloadHandler: DownloadHandler by lazy { getKoin().get() }

    /**
     * Lazy for the same reason as [downloadHandler], and here it also breaks a cycle: the handler
     * already depends on this repository (it calls [recoverQueue] whenever it saves the queue).
     */
    private val mediaPlayerHandler: MediaPlayerHandler by lazy { getKoin().get() }

    /**
     * Note the side effect: liking a song can start a download, when the user has asked for that.
     *
     * Deliberately one-way. It fires only on the way *in* (`likeStatus == 1`) and only for songs
     * not already offline, so re-liking something you already have does not queue it twice, and
     * unliking never removes a file — the user downloaded it, only they should undo that.
     */
    override suspend fun updateLikeStatus(
        videoId: String,
        likeStatus: Int,
    ) = withContext(Dispatchers.IO) {
        localDataSource.updateLiked(likeStatus, videoId)
        if (likeStatus == 1 && dataStoreManager.autoDownloadLikedSongs.first() == TRUE) {
            val song = localDataSource.getSong(videoId)
            if (song != null && song.downloadState != DownloadState.STATE_DOWNLOADED) {
                Logger.d(TAG, "Auto-downloading liked song: $videoId")
                downloadHandler.downloadTrack(videoId, song.title, song.thumbnails.orEmpty())
            }
        }
        // Always mirror the like to the signed-in YouTube account — there is no settings
        // toggle for this; the user asked for it to be simply on. Signed out, the calls
        // fail quietly and only the local like stands.
        if (likeStatus == 1) {
            addToYouTubeLiked(videoId).collect { result ->
                Logger.d(TAG, "updateLikeStatus -> addToYouTubeLiked: $result")
            }
        } else {
            removeFromYouTubeLiked(videoId).collect { result ->
                Logger.d(TAG, "updateLikeStatus -> removeFromYouTubeLiked: $result")
            }
        }
    }

    override fun updateSongInLibrary(
        inLibrary: LocalDateTime,
        videoId: String,
    ): Flow<Int> = flow { emit(localDataSource.updateSongInLibrary(inLibrary, videoId)) }.flowOn(Dispatchers.IO)

    override suspend fun updateDurationSeconds(
        durationSeconds: Int,
        videoId: String,
    ) = withContext(Dispatchers.IO) {
        localDataSource.updateDurationSeconds(
            durationSeconds,
            videoId,
        )
    }

    override fun getMostPlayedSongs(): Flow<List<SongEntity>> = localDataSource.getMostPlayedSongs()

    override suspend fun updateDownloadState(
        videoId: String,
        downloadState: Int,
    ) = withContext(Dispatchers.IO) {
        localDataSource.updateDownloadState(
            downloadState,
            videoId,
        )
    }

    override suspend fun updateUnavailable(
        videoId: String,
        isUnavailable: Boolean,
    ) = withContext(Dispatchers.IO) {
        localDataSource.updateUnavailable(
            videoId = videoId,
            isUnavailable = isUnavailable,
        )
    }

    override suspend fun resetAllUnavailable() =
        withContext(Dispatchers.IO) {
            localDataSource.resetAllUnavailable()
        }

    override suspend fun insertSongInfo(songInfo: SongInfoEntity) =
        withContext(Dispatchers.IO) {
            localDataSource.insertSongInfo(songInfo)
        }

    override suspend fun getSongInfoEntity(videoId: String): Flow<SongInfoEntity?> =
        flow { emit(localDataSource.getSongInfo(videoId)) }.flowOn(Dispatchers.IO)

    override suspend fun recoverQueue(temp: List<Track>) {
        val queueEntity = QueueEntity(listTrack = temp)
        withContext(Dispatchers.IO) { localDataSource.recoverQueue(queueEntity) }
    }

    override suspend fun removeQueue() {
        withContext(Dispatchers.IO) { localDataSource.deleteQueue() }
    }

    override suspend fun getSavedQueue(): Flow<List<QueueEntity>?> =
        flow {
            emit(localDataSource.getQueue())
        }.flowOn(Dispatchers.IO)

    override fun getContinueTrack(
        playlistId: String,
        continuation: String,
        fromPlaylist: Boolean,
    ): Flow<Pair<ArrayList<Track>?, String?>> =
        flow {
            runCatching {
                var newContinuation: String? = null
                Logger.d(TAG, "getContinueTrack -> playlistId: $playlistId")
                Logger.d(TAG, "getContinueTrack -> continuation: $continuation")
                if (!fromPlaylist) {
                    youTube
                        .next(
                            if (playlistId.startsWith("RRDAMVM")) {
                                WatchEndpoint(videoId = playlistId.removePrefix("RRDAMVM"))
                            } else {
                                WatchEndpoint(playlistId = playlistId)
                            },
                            continuation = continuation,
                        ).onSuccess { next ->
                            val data: ArrayList<SongItem> = arrayListOf()
                            // Only this branch can be a radio — the `else` below continues a real
                            // playlist. `RRDAMVM…` counts as one too: it is YouTube's other
                            // spelling for the radio of a single video, which `isRadioQueueId`
                            // deliberately does not match because it never appears as a queue's
                            // own playlistId.
                            val isRadio =
                                playlistId.startsWith("RRDAMVM") || playlistId.isRadioQueueId()
                            data.addAll(next.items.filterRadioItems(dataStoreManager, isRadio))
                            newContinuation = next.continuation
                            emit(Pair(data.toListTrack(), newContinuation))
                        }.onFailure { exception ->
                            if (exception is CancellationException) throw exception
                            exception.printStackTrace()
                            emit(Pair(null, null))
                        }
                } else {
                    youTube
                        .customQuery(
                            browseId = null,
                            continuation = continuation,
                            setLogin = true,
                        ).onSuccess { values ->
                            Logger.d(TAG, "getPlaylistData -> continue: $continuation")
                            Logger.d(TAG, "getPlaylistData -> values: ${values.onResponseReceivedActions}")
                            val dataMore: List<SongItem> =
                                values.onResponseReceivedActions
                                    ?.firstOrNull()
                                    ?.appendContinuationItemsAction
                                    ?.continuationItems
                                    ?.apply {
                                        Logger.w(TAG, "getContinueTrack -> dataMore: ${this.size}")
                                    }?.mapNotNull {
                                        NextPage.fromMusicResponsiveListItemRenderer(
                                            it.musicResponsiveListItemRenderer ?: return@mapNotNull null,
                                        )
                                    } ?: emptyList()
                            val filteredMore = dataMore.filterExplicitIfDisabled(dataStoreManager)
                            newContinuation =
                                values.getPlaylistContinuation()
                            emit(
                                Pair<ArrayList<Track>?, String?>(
                                    filteredMore.toListTrack(),
                                    newContinuation,
                                ),
                            )
                        }.onFailure {
                            if (it is CancellationException) throw it
                            Logger.e(TAG, "getContinueTrack -> Error: ${it.message}")
                            emit(Pair(null, null))
                        }
                }
            }.onFailure {
                if (it is CancellationException) throw it
            }
        }.flowOn(Dispatchers.IO)

    private fun recordSongInfoSuccess(videoId: String) {
        songInfoHealthGuard.recordSuccess(videoId)
        NetworkCoordinator.clearOfflineOrDnsError()
    }

    private fun recordSongInfoFailure(
        videoId: String,
        error: Throwable,
        nowMs: Long,
    ) {
        val isOfflineOrDns = NetworkCoordinator.isOfflineNetworkError(error)
        val recordedOfficialDns =
            if (isOfflineOrDns) {
                NetworkCoordinator.recordOfflineOrDnsError(nowMs, error, knownOfficialYouTubeHost = true)
            } else {
                false
            }
        songInfoHealthGuard.recordFailure(
            videoId = videoId,
            isOfflineOrDns = isOfflineOrDns,
            isTransient = NetworkCoordinator.isTransientNetworkError(error),
            recordedOfficialDns = recordedOfficialDns,
            nowMs = nowMs,
        )
    }

    @OptIn(ExperimentalTime::class)
    override fun getSongInfo(videoId: String): Flow<SongInfoEntity?> =
        flow {
            val id =
                if (videoId.contains(MERGING_DATA_TYPE.VIDEO)) {
                    videoId.removePrefix(MERGING_DATA_TYPE.VIDEO)
                } else {
                    videoId
                }
            val cached = runCatching { localDataSource.getSongInfo(id) }.getOrNull()
            if (cached != null) {
                emit(cached)
            }
            val nowMs = Clock.System.now().toEpochMilliseconds()
            if (!NetworkCoordinator.isOnline ||
                NetworkCoordinator.isRecentOfflineOrDnsError(nowMs) ||
                songInfoHealthGuard.isCircuitOpen(nowMs) ||
                songInfoHealthGuard.isTrackNegativelyCached(id, nowMs)
            ) {
                Logger.d(TAG, "getSongInfo skipped for $id (offline/circuit/negative-cache)")
                if (cached == null) {
                    emit(null)
                }
                return@flow
            }
            var ownerDeferred: kotlinx.coroutines.CompletableDeferred<SongInfoEntity?>? = null
            val existingDeferred =
                songInfoInFlightMutex.withLock {
                    songInfoInFlight[id] ?: kotlinx.coroutines.CompletableDeferred<SongInfoEntity?>().also { created ->
                        songInfoInFlight[id] = created
                        ownerDeferred = created
                    }
                }
            val owner = ownerDeferred
            if (owner == null) {
                val sharedResult = runCatching { existingDeferred.await() }.getOrNull()
                if (sharedResult != null) {
                    emit(sharedResult)
                } else if (cached == null) {
                    emit(null)
                }
                return@flow
            }
            var fetched: SongInfoEntity? = null
            try {
                songInfoSemaphore.withPermit {
                    youTube
                        .getSongInfo(id)
                        .onSuccess { songInfo ->
                            recordSongInfoSuccess(id)
                            val song =
                                SongInfoEntity(
                                    videoId = songInfo.videoId,
                                    author = songInfo.author,
                                    authorId = songInfo.authorId,
                                    authorThumbnail = songInfo.authorThumbnail,
                                    description = songInfo.description,
                                    uploadDate = songInfo.uploadDate,
                                    subscribers = songInfo.subscribers,
                                    viewCount = songInfo.viewCount,
                                    like = songInfo.like,
                                    dislike = songInfo.dislike,
                                )
                            fetched = song
                            insertSongInfo(song)
                        }.onFailure { error ->
                            if (error is CancellationException) throw error
                            recordSongInfoFailure(id, error, Clock.System.now().toEpochMilliseconds())
                            if (!NetworkCoordinator.isOnline || NetworkCoordinator.isOfflineNetworkError(error)) {
                                Logger.d(TAG, "getSongInfo offline/DNS error for $id: ${error.message}")
                            } else {
                                Logger.w(TAG, "getSongInfo failed for $id: ${error.message}")
                            }
                        }
                }
                owner.complete(fetched)
                if (fetched != null) {
                    emit(fetched)
                } else if (cached == null) {
                    emit(getSongInfoEntity(videoId).lastOrNull())
                }
            } catch (e: CancellationException) {
                owner.cancel(e)
                throw e
            } catch (e: Exception) {
                owner.complete(null)
                if (cached == null) {
                    emit(null)
                }
            } finally {
                songInfoInFlightMutex.withLock {
                    if (songInfoInFlight[id] === owner) {
                        songInfoInFlight.remove(id)
                    }
                }
            }
        }.flowOn(Dispatchers.IO)

    @OptIn(ExperimentalTime::class)
    override suspend fun getLikeStatus(videoId: String): Flow<YouTubeLikeStatus> =
        flow {
            val nowMs = Clock.System.now().toEpochMilliseconds()
            if (!NetworkCoordinator.isOnline ||
                NetworkCoordinator.isRecentOfflineOrDnsError(nowMs) ||
                songInfoHealthGuard.isCircuitOpen(nowMs)
            ) {
                Logger.d(TAG, "getLikeStatus skipped for $videoId (offline/DNS/circuit open)")
                emit(YouTubeLikeStatus.INDIFFERENT)
                return@flow
            }
            runCatching {
                youTube
                    .getLikedInfo(videoId)
                    .onSuccess {
                        emit(
                            when (it) {
                                LikeStatus.LIKE -> YouTubeLikeStatus.LIKE
                                LikeStatus.DISLIKE -> YouTubeLikeStatus.DISLIKE
                                LikeStatus.INDIFFERENT -> YouTubeLikeStatus.INDIFFERENT
                            },
                        )
                    }.onFailure {
                        if (it is CancellationException) throw it
                        if (NetworkCoordinator.isOfflineNetworkError(it)) {
                            NetworkCoordinator.recordOfflineOrDnsError(
                                nowMs = Clock.System.now().toEpochMilliseconds(),
                                error = it,
                                knownOfficialYouTubeHost = true,
                            )
                        }
                        if (!NetworkCoordinator.isOnline || NetworkCoordinator.isOfflineNetworkError(it)) {
                            Logger.d(TAG, "getLikeStatus offline/DNS error for $videoId: ${it.message}")
                        } else {
                            Logger.w(TAG, "getLikeStatus failed for $videoId: ${it.message}")
                        }
                        emit(YouTubeLikeStatus.INDIFFERENT)
                    }
            }.onFailure {
                if (it is CancellationException) throw it
            }
        }.flowOn(Dispatchers.IO)

    override suspend fun addToYouTubeLiked(mediaId: String?): Flow<Int> =
        flow {
            if (mediaId != null) {
                runCatching {
                    youTube
                        .addToLiked(mediaId)
                        .onSuccess {
                            Logger.d(TAG, "Liked -> Success: $it")
                            emit(it)
                        }.onFailure {
                            if (it is CancellationException) throw it
                            it.printStackTrace()
                            emit(0)
                        }
                }.onFailure {
                    if (it is CancellationException) throw it
                }
            }
        }.flowOn(Dispatchers.IO)

    override suspend fun addToYouTubeDisliked(mediaId: String?): Flow<Int> =
        flow {
            if (mediaId != null) {
                runCatching {
                    youTube
                        .addToDisliked(mediaId)
                        .onSuccess {
                            Logger.d(TAG, "Disliked -> Success: $it")
                            emit(it)
                        }.onFailure {
                            if (it is CancellationException) throw it
                            it.printStackTrace()
                            emit(0)
                        }
                }.onFailure {
                    if (it is CancellationException) throw it
                }
            }
        }.flowOn(Dispatchers.IO)

    override suspend fun removeFromYouTubeLiked(mediaId: String?): Flow<Int> =
        flow {
            if (mediaId != null) {
                runCatching {
                    youTube
                        .removeFromLiked(mediaId)
                        .onSuccess {
                            Logger.d(TAG, "Liked -> Success: $it")
                            emit(it)
                        }.onFailure {
                            if (it is CancellationException) throw it
                            it.printStackTrace()
                            emit(0)
                        }
                }.onFailure {
                    if (it is CancellationException) throw it
                }
            }
        }.flowOn(Dispatchers.IO)

    override fun downloadToFile(
        track: Track,
        path: String,
        videoId: String,
        isVideo: Boolean,
    ): Flow<DownloadProgress> =
        flow {
            val requestedItag = QUALITY.itagOf(dataStoreManager.downloadQuality.first())
            emitAll(
                youTube
                    .download(
                        track.toSongItemForDownload(),
                        path,
                        videoId,
                        isVideo,
                        requestedItag = requestedItag,
                    ).map {
                        DownloadProgress(
                            audioDownloadProgress = it.audioDownloadProgress,
                            videoDownloadProgress = it.videoDownloadProgress,
                            downloadSpeed = it.downloadSpeed,
                            errorMessage = it.errorMessage,
                            isMerging = it.isMerging,
                            isError = it.isError,
                            isDone = it.isDone,
                        )
                    },
            )
        }

    override fun getRelatedData(videoId: String): Flow<Resource<Pair<List<Track>, String?>>> =
        flow {
            runCatching {
                val radioAudioOnly = dataStoreManager.radioAudioOnly.first() == TRUE
                val explicitEnabled = dataStoreManager.explicitContentEnabled.first() != FALSE
                fetchRelatedTracksWithFallback(
                    videoId = videoId,
                    radioAudioOnly = radioAudioOnly,
                    watchVideoInsteadOfPlayingAudio = false,
                    explicitContentEnabled = explicitEnabled,
                ) { endpoint ->
                    youTube.next(endpoint)
                }.onSuccess { (items, nextContinuation) ->
                    emit(Resource.Success<Pair<List<Track>, String?>>(Pair(items.toListTrack().toList(), nextContinuation)))
                }.onFailure { exception ->
                    if (exception is CancellationException) throw exception
                    exception.printStackTrace()
                    emit(Resource.Error<Pair<List<Track>, String?>>(exception.message.toString()))
                }
            }.onFailure {
                if (it is CancellationException) throw it
            }
        }.flowOn(Dispatchers.IO)

    override fun getComments(videoId: String): Flow<Resource<YouTubeCommentsPage?>> =
        flow {
            youTube
                .comments(videoId)
                .onSuccess {
                    Logger.i(
                        COMMENTS_TAG,
                        if (it == null) "Comments for $videoId: turned off" else "Comments for $videoId: ${it.header?.countText}, ${it.comments.size} on the first page",
                    )
                    emit(Resource.Success<YouTubeCommentsPage?>(it?.toYouTubeCommentsPage()))
                }
                .onFailure {
                    if (it is CancellationException) throw it
                    if (shouldLogCommentsAsOfflineWarning(NetworkCoordinator.isOnline, it)) {
                        Logger.w(COMMENTS_TAG, "Comments for $videoId unavailable while offline: ${it.message}")
                    } else {
                        Logger.e(COMMENTS_TAG, "Comments for $videoId failed", it)
                    }
                    emit(Resource.Error<YouTubeCommentsPage?>(it.message.toString()))
                }
        }.flowOn(Dispatchers.IO)

    override fun getCommentsPage(token: String): Flow<Resource<YouTubeCommentsPage>> =
        flow {
            youTube
                .commentsPage(token)
                .onSuccess { emit(Resource.Success(it.toYouTubeCommentsPage())) }
                .onFailure {
                    if (it is CancellationException) throw it
                    if (shouldLogCommentsAsOfflineWarning(NetworkCoordinator.isOnline, it)) {
                        Logger.w(COMMENTS_TAG, "Comments page unavailable while offline: ${it.message}")
                    } else {
                        Logger.e(COMMENTS_TAG, "Comments page failed", it)
                    }
                    emit(Resource.Error<YouTubeCommentsPage>(it.message.toString()))
                }
        }.flowOn(Dispatchers.IO)

    override fun postComment(
        createCommentParams: String,
        text: String,
    ): Flow<Resource<YouTubeComment?>> =
        flow {
            youTube
                .createComment(createCommentParams, text)
                .onSuccess {
                    Logger.i(COMMENTS_TAG, "Comment posted, returned=${it != null}")
                    emit(Resource.Success<YouTubeComment?>(it?.toYouTubeComment()))
                }.onFailure {
                    if (it is CancellationException) throw it
                    Logger.e(COMMENTS_TAG, "Posting a comment failed", it)
                    emit(Resource.Error<YouTubeComment?>(it.message.toString()))
                }
        }.flowOn(Dispatchers.IO)

    override fun postCommentReply(
        createReplyParams: String,
        text: String,
    ): Flow<Resource<YouTubeComment?>> =
        flow {
            youTube
                .createCommentReply(createReplyParams, text)
                .onSuccess {
                    Logger.i(COMMENTS_TAG, "Reply posted, returned=${it != null}")
                    emit(Resource.Success<YouTubeComment?>(it?.toYouTubeComment()))
                }.onFailure {
                    if (it is CancellationException) throw it
                    Logger.e(COMMENTS_TAG, "Posting a reply failed", it)
                    emit(Resource.Error<YouTubeComment?>(it.message.toString()))
                }
        }.flowOn(Dispatchers.IO)

    override fun performCommentAction(action: String): Flow<Resource<Unit>> =
        flow {
            youTube
                .performCommentAction(action)
                .onSuccess { emit(Resource.Success(Unit)) }
                .onFailure {
                    if (it is CancellationException) throw it
                    Logger.e(COMMENTS_TAG, "Comment action failed", it)
                    emit(Resource.Error<Unit>(it.message.toString()))
                }
        }.flowOn(Dispatchers.IO)

    override fun getRadioFromEndpoint(endpoint: YouTubeWatchEndpoint): Flow<Resource<Pair<List<Track>, String?>>> =
        flow {
            runCatching {
                youTube
                    .next(endpoint.toWatchEndpoint())
                    .onSuccess { next ->
                        val items =
                            next.items.filterRadioItems(
                                dataStoreManager = dataStoreManager,
                                isRadio = endpoint.playlistId?.isRadioQueueId() == true,
                            )
                        emit(Resource.Success(Pair(items.toListTrack(), next.continuation)))
                    }.onFailure {
                        if (it is CancellationException) throw it
                        it.printStackTrace()
                        emit(Resource.Error(it.message ?: "Error"))
                    }
            }.onFailure {
                if (it is CancellationException) throw it
            }
        }

    override suspend fun getVideoCounterpartId(
        videoId: String,
        title: String?,
        artist: String?,
        durationSec: Int?,
    ): String? {
        if (videoId.isBlank() || !NetworkCoordinator.isOnline) return null
        return withContext(Dispatchers.IO) {
            youTube
                .fetchVideoCounterpartId(
                    videoId = videoId,
                    title = title,
                    artist = artist,
                    durationSec = durationSec,
                ).getOrNull()
        }
    }
}

private const val SMART_DOWNLOADS_WINDOW_DAYS = 30
private const val SMART_DOWNLOADS_HALF_LIFE_DAYS = 14.0
private const val MILLIS_PER_DAY = 86_400_000.0

/**
 * The songs in [plays], best Smart downloads score first. Each play adds how much of the song was
 * heard (0..1; a song with no stored length counts as heard in full) times how recent it is, halving
 * every 14 days: a song played through this week outranks one played more often a month ago, and a
 * play skipped at a quarter counts a quarter. Ties go to the song played most recently.
 *
 * Both sides are encoded the way `Converters` stores timestamps (the local wall clock read as UTC),
 * so their difference is the real age whatever the device's time zone.
 */
private fun rankBySmartDownloadScore(
    plays: List<SongPlaySample>,
    now: LocalDateTime,
): List<String> {
    val nowMillis = now.toInstant(TimeZone.UTC).toEpochMilliseconds()
    val scores = HashMap<String, Double>()
    val lastPlayed = HashMap<String, Long>()
    for (play in plays) {
        val playedMillis = play.timestamp.toInstant(TimeZone.UTC).toEpochMilliseconds()
        val heard =
            if (play.durationSecond > 0) (play.listenedSecond.toDouble() / play.durationSecond).coerceIn(0.0, 1.0) else 1.0
        val ageDays = ((nowMillis - playedMillis) / MILLIS_PER_DAY).coerceAtLeast(0.0)
        scores[play.videoId] = (scores[play.videoId] ?: 0.0) + heard * 0.5.pow(ageDays / SMART_DOWNLOADS_HALF_LIFE_DAYS)
        lastPlayed[play.videoId] = maxOf(lastPlayed[play.videoId] ?: playedMillis, playedMillis)
    }
    return scores.keys.sortedWith(
        compareByDescending<String> { scores.getValue(it) }.thenByDescending { lastPlayed.getValue(it) },
    )
}

internal fun shouldLogCommentsAsOfflineWarning(
    isOnline: Boolean,
    error: Throwable,
): Boolean = !isOnline || NetworkCoordinator.isOfflineNetworkError(error)
