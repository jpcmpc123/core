package com.maxrave.data.repository

import com.maxrave.common.NetworkCoordinator
import com.maxrave.domain.data.entities.NewFormatEntity
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StreamRepositoryEncodeEvictionTest {
    @AfterTest
    fun tearDown() {
        NetworkCoordinator.resetForTest()
    }

    private fun format(
        itag: Int = 251,
        contentLength: Long? = 3_000_000L,
        lengthSeconds: Int? = 180,
    ) = NewFormatEntity(
        videoId = "vid1",
        itag = itag,
        mimeType = "audio/webm",
        codecs = "opus",
        bitrate = 128000,
        sampleRate = 48000,
        contentLength = contentLength,
        loudnessDb = -2.0f,
        lengthSeconds = lengthSeconds,
        playbackTrackingVideostatsPlaybackUrl = null,
        playbackTrackingAtrUrl = null,
        playbackTrackingVideostatsWatchtimeUrl = null,
        cpn = null,
    )

    @Test
    fun minorVarianceWithinToleranceDoesNotEvict() {
        val stored = format(itag = 251, contentLength = 3_000_000L, lengthSeconds = 180)
        // 0.5% delta (15 KB <= max(16 KB, 30 KB))
        val updated = format(itag = 251, contentLength = 3_015_000L, lengthSeconds = 181)
        assertFalse(shouldEvictForEncodeChange(stored, updated))

        // Small file: 12 KB delta is <= 16 KB minimum tolerance
        val smallStored = format(itag = 251, contentLength = 500_000L, lengthSeconds = 60)
        val smallUpdated = format(itag = 251, contentLength = 512_000L, lengthSeconds = 60)
        assertFalse(shouldEvictForEncodeChange(smallStored, smallUpdated))
    }

    @Test
    fun largeContentLengthDeltaTriggersEviction() {
        val stored = format(itag = 251, contentLength = 3_000_000L, lengthSeconds = 180)
        val updated = format(itag = 251, contentLength = 3_150_000L, lengthSeconds = 180) // 5%
        assertTrue(shouldEvictForEncodeChange(stored, updated))

        val smallStored = format(itag = 251, contentLength = 500_000L, lengthSeconds = 60)
        val smallUpdated = format(itag = 251, contentLength = 550_000L, lengthSeconds = 60) // 50 KB
        assertTrue(shouldEvictForEncodeChange(smallStored, smallUpdated))
    }

    @Test
    fun differentItagOrDurationDiffTriggersEviction() {
        val stored = format(itag = 251, contentLength = 3_000_000L, lengthSeconds = 180)
        assertTrue(shouldEvictForEncodeChange(stored, format(itag = 249, contentLength = 3_000_000L, lengthSeconds = 180)))
        assertTrue(shouldEvictForEncodeChange(stored, format(itag = 251, contentLength = 3_000_000L, lengthSeconds = 182)))
    }

    @Test
    fun activeMediaIdListenerFiresOnChangeAndClearsOnReset() {
        val events = mutableListOf<Pair<String?, String?>>()
        NetworkCoordinator.registerActiveMediaIdListener { prev, next ->
            events += prev to next
        }
        NetworkCoordinator.activeMediaId = "songA"
        NetworkCoordinator.activeMediaId = "songA" // unchanged, no duplicate
        NetworkCoordinator.activeMediaId = "songB"
        NetworkCoordinator.activeMediaId = null

        assertEquals(
            listOf(
                null to "songA",
                "songA" to "songB",
                "songB" to null,
            ),
            events,
        )

        NetworkCoordinator.resetForTest()
        events.clear()
        NetworkCoordinator.activeMediaId = "songC"
        assertTrue(events.isEmpty())
    }
}
