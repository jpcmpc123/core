package com.maxrave.domain.mediaservice.handler

import com.maxrave.common.LOCAL_DEVICE_PLAYLIST_ID
import com.maxrave.common.isLocalDeviceAudioId
import com.maxrave.domain.data.model.browse.album.Track
import com.maxrave.domain.utils.MusicVideoType

const val LOCAL_DEVICE_AUDIO_SEARCH_PLAYLIST_ID = "LOCAL_DEVICE_AUDIO_SEARCH"

/**
 * Centralized guard deciding whether Endless Queue may append radio tracks past the end of a queue.
 *
 * Allows dynamic lists (`playlistId == null`, such as Favorites, Most played, Cached, Monthly recap,
 * Analytics, Suggestions, and Artist Popular songs) when online, while strictly blocking offline state,
 * finite queues flagged with `allowEndlessQueue = false` (Downloads, On-Device, Podcasts), local device
 * tracks, podcasts, and already-active `RDAMVM<lastTrack>` radio seeds.
 */
object EndlessQueuePolicy {
    fun isPodcastQueue(
        data: QueueData.Data,
        lastTrack: Track?,
    ): Boolean =
        data.playlistType == PlaylistType.PODCAST ||
            data.playlistId?.removePrefix("VL")?.startsWith("MPSP") == true ||
            lastTrack?.category.equals("Podcast", ignoreCase = true) ||
            lastTrack?.resultType.equals("Podcast", ignoreCase = true) ||
            MusicVideoType.isPodcast(lastTrack?.videoType)

    fun isLocalDeviceQueue(
        data: QueueData.Data,
        lastTrack: Track?,
    ): Boolean =
        data.playlistId == LOCAL_DEVICE_PLAYLIST_ID ||
            data.playlistId == LOCAL_DEVICE_AUDIO_SEARCH_PLAYLIST_ID ||
            (lastTrack != null && isLocalDeviceAudioId(lastTrack.videoId))

    fun canExtendQueue(
        data: QueueData.Data,
        lastTrack: Track?,
        isOnline: Boolean,
    ): Boolean {
        if (lastTrack == null) return false
        if (!isOnline) return false
        if (!data.allowEndlessQueue) return false
        if (isLocalDeviceQueue(data, lastTrack)) return false
        if (isPodcastQueue(data, lastTrack)) return false
        if ("RDAMVM${lastTrack.videoId}" == data.playlistId) return false
        return true
    }
}
