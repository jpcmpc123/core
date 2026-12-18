package com.maxrave.data.repository

import kotlin.test.Test
import kotlin.test.assertEquals

class CachedAudioFormatEvictionTest {
    private val atv = OmvAudioTargetResolver.PositiveMapping("ATVID", 179)

    @Test
    fun omvMappedToAtvKeepsAtvDurationFormat() {
        val d = evaluateCachedAudioFormatEviction("MUSIC_VIDEO_TYPE_OMV", 181, 179, null, atv)
        assertEquals(CachedAudioFormatDecision.KEEP_VERIFIED, d)
    }

    @Test
    fun unmappedDurationMismatchEvicts() {
        val d = evaluateCachedAudioFormatEviction("MUSIC_VIDEO_TYPE_OMV", 181, 179, null, null)
        assertEquals(CachedAudioFormatDecision.EVICT_DURATION_MISMATCH, d)
    }

    @Test
    fun docIdOfAnotherVideoEvicts() {
        val d = evaluateCachedAudioFormatEviction("MUSIC_VIDEO_TYPE_OMV", 181, 179, "https://x/y?docid=OTHER&a=1", atv)
        assertEquals(CachedAudioFormatDecision.EVICT_OMV_UPGRADE, d)
    }

    @Test
    fun matchingDurationKeeps() {
        val d = evaluateCachedAudioFormatEviction("MUSIC_VIDEO_TYPE_ATV", 180, 180, null, null)
        assertEquals(CachedAudioFormatDecision.KEEP_VERIFIED, d)
    }

    @Test
    fun jsonRoundTripKeepsDurationAndReadsLegacy() {
        val r = OmvAudioTargetResolver()
        r.hydratePositiveEntriesJson("""{"a":"B","c":{"atvId":"D","atvDurationSec":179}}""")
        assertEquals(null, r.mappedAtvEntryOf("a")?.atvDurationSec)
        assertEquals(179, r.mappedAtvEntryOf("c")?.atvDurationSec)
        val r2 = OmvAudioTargetResolver()
        r2.hydratePositiveEntriesJson(r.encodePositiveEntriesJson())
        assertEquals("D", r2.mappedAtvOf("c"))
        assertEquals(179, r2.mappedAtvEntryOf("c")?.atvDurationSec)
        assertEquals("B", r2.mappedAtvOf("a"))
    }
}
