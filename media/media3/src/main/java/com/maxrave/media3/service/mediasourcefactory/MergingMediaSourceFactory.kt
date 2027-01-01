package com.maxrave.media3.service.mediasourcefactory

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.maxrave.common.MERGING_DATA_TYPE
import com.maxrave.common.isLocalDeviceAudioId
import com.maxrave.common.localDeviceAudioContentUriString
import com.maxrave.domain.data.player.LiveStreamRegistry
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.logger.Logger
import com.maxrave.media3.extension.isFullyCached
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

internal object CorruptDownloadCacheBypass {
    private val bypassedIds = ConcurrentHashMap.newKeySet<String>()

    fun bypass(mediaId: String) {
        val baseId = mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO)
        if (baseId.isBlank()) return
        bypassedIds.add(baseId)
        bypassedIds.add("${MERGING_DATA_TYPE.VIDEO}$baseId")
    }

    fun clear(mediaId: String) {
        val baseId = mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO)
        if (baseId.isBlank()) return
        bypassedIds.remove(baseId)
        bypassedIds.remove("${MERGING_DATA_TYPE.VIDEO}$baseId")
    }

    fun isBypassed(key: String?): Boolean = key != null && key in bypassedIds
}

@UnstableApi
internal class MergingMediaSourceFactory(
    private val defaultMediaSourceFactory: DefaultMediaSourceFactory,
    // HLS over plain HTTP, for live broadcasts only — see LiveStreamPlayback.kt.
    private val liveStreamMediaSourceFactory: MediaSource.Factory,
    private val localFileMediaSourceFactory: MediaSource.Factory,
    private val dataStoreManager: DataStoreManager,
    private val context: Context,
    private val downloadCache: Cache,
    private val playerCache: Cache,
    coroutineScope: CoroutineScope,
) : MediaSource.Factory {
    @Volatile
    private var watchVideoEnabled: Boolean = false

    init {
        coroutineScope.launch(Dispatchers.IO) {
            dataStoreManager.watchVideoInsteadOfPlayingAudio
                .distinctUntilChanged()
                .collect { value ->
                    watchVideoEnabled = value == DataStoreManager.Values.TRUE
                }
        }
    }

    override fun setDrmSessionManagerProvider(drmSessionManagerProvider: DrmSessionManagerProvider): MediaSource.Factory {
        defaultMediaSourceFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
        liveStreamMediaSourceFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
        localFileMediaSourceFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
        return this
    }

    override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: LoadErrorHandlingPolicy): MediaSource.Factory {
        defaultMediaSourceFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        liveStreamMediaSourceFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        localFileMediaSourceFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        return this
    }

    override fun getSupportedTypes(): IntArray = defaultMediaSourceFactory.supportedTypes

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        if (isLocalDeviceAudioId(mediaItem.mediaId)) {
            val contentUri =
                localDeviceAudioContentUriString(mediaItem.mediaId)?.let(Uri::parse)
                    ?: mediaItem.localConfiguration?.uri
                    ?: Uri.EMPTY
            return localFileMediaSourceFactory.createMediaSource(
                mediaItem
                    .buildUpon()
                    .setUri(contentUri)
                    .setCustomCacheKey(null)
                    .build(),
            )
        }
        if (LiveStreamRegistry.isLive(mediaItem.mediaId)) {
            // One HLS playlist carrying audio and video together: no merge, and none of the
            // progressive resolver's caching or chunking.
            Logger.d("Merging Media Source", "${mediaItem.mediaId} is live; building an HLS source")
            return liveStreamMediaSourceFactory.createMediaSource(
                mediaItem
                    .buildUpon()
                    .setUri(LiveStreamPlaylistUri.forVideo(mediaItem.mediaId))
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    .build(),
            )
        }
        Logger.d("Merging Media Source", mediaItem.mediaMetadata.description.toString())
        val getVideo = watchVideoEnabled
        Logger.d("Merging Media Source", getVideo.toString())
        if (mediaItem.mediaMetadata.description == MERGING_DATA_TYPE.VIDEO && getVideo && !isVideoUnreachable(mediaItem.mediaId)) {
            val videoItem =
                mediaItem
                    .buildUpon()
                    .setMediaId("${MERGING_DATA_TYPE.VIDEO}${mediaItem.mediaId}")
                    .setCustomCacheKey("${MERGING_DATA_TYPE.VIDEO}${mediaItem.mediaId}")
                    .build()
            return MergingMediaSource(
                defaultMediaSourceFactory.createMediaSource(videoItem),
                defaultMediaSourceFactory.createMediaSource(mediaItem),
            )
        } else {
            return defaultMediaSourceFactory.createMediaSource(mediaItem)
        }

//        val default = defaultMediaSourceFactory.createMediaSource(mediaItem.buildUpon().setMediaId("AUDIO-${mediaItem.mediaId}").build())
    }

    fun isTrackDownloadedLocally(
        mediaId: String,
        description: String?,
    ): Boolean {
        if (isLocalDeviceAudioId(mediaId)) return true
        if (CorruptDownloadCacheBypass.isBypassed(mediaId)) return false
        if (!downloadCache.isFullyCached(mediaId, 0L)) return false
        val needsVideo = description == MERGING_DATA_TYPE.VIDEO && watchVideoEnabled
        return !needsVideo || downloadCache.isFullyCached("${MERGING_DATA_TYPE.VIDEO}$mediaId", 0L)
    }

    fun isTrackFullyInPlayerCache(mediaId: String): Boolean {
        if (isLocalDeviceAudioId(mediaId)) return false
        return runCatching { playerCache.isFullyCached(mediaId, 0L) }.getOrDefault(false)
    }

    /**
     * Evicts all spans of [mediaId] (audio + video) from `PLAYER_CACHE`.
     * Callers MUST stop and clear the active player first and invoke this on `Dispatchers.IO`
     * so `SimpleCache` holds no locked spans.
     */
    fun evictPlayerCacheResource(mediaId: String) {
        val baseId = mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO)
        if (baseId.isBlank()) return
        runCatching { playerCache.removeResource(baseId) }
        runCatching { playerCache.removeResource("${MERGING_DATA_TYPE.VIDEO}$baseId") }
    }

    /**
     * When a track served from `DOWNLOAD_CACHE` fails container parsing, bypass `DOWNLOAD_CACHE`
     * immediately in memory and permanently evict only that track's corrupt spans from
     * `downloadCache` on `Dispatchers.IO` without affecting any other downloaded track.
     */
    fun purgeCorruptDownloadCacheResource(mediaId: String): Boolean {
        val baseId = mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO)
        if (baseId.isBlank()) return false
        val videoKey = "${MERGING_DATA_TYPE.VIDEO}$baseId"
        val hasDownloadSpans =
            runCatching {
                downloadCache.getCachedSpans(baseId).isNotEmpty() ||
                    downloadCache.getCachedSpans(videoKey).isNotEmpty()
            }.getOrDefault(false)
        if (hasDownloadSpans) {
            CorruptDownloadCacheBypass.bypass(baseId)
            runCatching { downloadCache.removeResource(baseId) }
            runCatching { downloadCache.removeResource(videoKey) }
        }
        return hasDownloadSpans
    }

    fun bypassDownloadCacheIfCorrupt(mediaId: String): Boolean = purgeCorruptDownloadCacheResource(mediaId)

    // A track downloaded while video playback was off holds its audio only. Offline, its video
    // half can be neither read nor fetched, and one failing half fails the whole merged source.
    private fun isVideoUnreachable(mediaId: String): Boolean =
        !CorruptDownloadCacheBypass.isBypassed(mediaId) &&
            downloadCache.isFullyCached(mediaId, 0L) &&
            !downloadCache.isFullyCached("${MERGING_DATA_TYPE.VIDEO}$mediaId", 0L) &&
            !isOnline()

    private fun isOnline(): Boolean {
        val connectivityManager = context.getSystemService(ConnectivityManager::class.java) ?: return true
        return connectivityManager
            .getNetworkCapabilities(connectivityManager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }
}