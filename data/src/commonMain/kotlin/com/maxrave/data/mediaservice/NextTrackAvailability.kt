package com.maxrave.data.mediaservice

import com.maxrave.common.MERGING_DATA_TYPE
import com.maxrave.domain.data.player.PlayerConstants
import com.maxrave.domain.mediaservice.handler.QueueData

/**
 * Resolves whether the Next button should stay enabled during queue rebuild transitions.
 *
 * When a track is tapped from a playlist/album, `setQueueData` populates [trackIds] first and
 * `addMediaItem(firstTrack)` fires `onMediaItemTransition` before `updateCatalog` finishes loading
 * the remaining items into ExoPlayer. Relying solely on [hasPlayerNextMediaItem] flashed the Next
 * button disabled for ~70 ms and dropped rapid taps; this checks [trackIds] while the player is
 * catching up, and preserves [previousNextAvailable] while `updateCatalog` temporarily clears the
 * list under [QueueData.StateSource.STATE_INITIALIZING].
 */
internal fun computeNextTrackAvailable(
    hasPlayerNextMediaItem: Boolean,
    previousNextAvailable: Boolean,
    queueState: QueueData.StateSource,
    repeatMode: Int,
    currentMediaId: String?,
    trackIds: List<String>,
    playerMediaItemCount: Int,
): Boolean {
    if (hasPlayerNextMediaItem) return true
    if (repeatMode == PlayerConstants.REPEAT_MODE_ALL && (trackIds.isNotEmpty() || playerMediaItemCount > 0)) {
        return true
    }
    if (trackIds.size > playerMediaItemCount && trackIds.size > 1) {
        val cleanId = currentMediaId?.removePrefix(MERGING_DATA_TYPE.VIDEO)
        val pos = if (cleanId != null) trackIds.indexOf(cleanId) else -1
        if (pos < 0 || pos < trackIds.lastIndex) return true
    }
    if (queueState == QueueData.StateSource.STATE_INITIALIZING && previousNextAvailable) {
        return true
    }
    return false
}
