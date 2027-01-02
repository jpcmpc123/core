package com.maxrave.kotlinytmusicscraper

import com.maxrave.kotlinytmusicscraper.models.Artist
import com.maxrave.kotlinytmusicscraper.models.VideoItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VideoCounterpartMatcherTest {
    private fun video(
        id: String,
        title: String,
        artist: String,
        duration: Int? = 220,
        musicVideoType: String? = "MUSIC_VIDEO_TYPE_OMV",
    ) = VideoItem(
        id = id,
        title = title,
        thumbnail = "",
        artists = listOf(Artist(name = artist, id = null)),
        duration = duration,
        musicVideoType = musicVideoType,
    )

    @Test
    fun `prefers official music video over lyric video and rejects karaoke or covers`() {
        val candidates =
            listOf(
                video("kar1", "LDN (Karaoke Version)", "Lily Allen", duration = 190),
                video("lyr1", "LDN (Lyrics)", "Lily Allen", duration = 190, musicVideoType = "MUSIC_VIDEO_TYPE_UGC"),
                video("omv1", "Lily Allen - LDN (Official Music Video)", "LilyAllenVEVO", duration = 195),
            )
        val picked =
            YouTube.VideoCounterpartMatcher.pickBestVideoCandidate(
                candidates = candidates,
                expectedTitle = "LDN",
                expectedArtist = "Lily Allen",
                expectedDurationSec = 190,
                excludeVideoId = "Xs181bsAgrw",
            )
        assertEquals("omv1", picked?.id)
    }

    @Test
    fun `allows official music video with intro or outro duration difference (3m40s song vs 5m13s MV)`() {
        val candidates =
            listOf(
                video("skank_mv", "Skank - Ainda Gosto Dela (Videoclipe Oficial)", "Skank", duration = 313),
            )
        val picked =
            YouTube.VideoCounterpartMatcher.pickBestVideoCandidate(
                candidates = candidates,
                expectedTitle = "Ainda gosto dela",
                expectedArtist = "Skank",
                expectedDurationSec = 220,
                excludeVideoId = "song_skank",
            )
        assertEquals("skank_mv", picked?.id)
    }

    @Test
    fun `rejects wrong artist, remix, and 1-hour loops`() {
        val candidates =
            listOf(
                video("wrong1", "LDN (Official Video)", "Other Artist", duration = 190),
                video("rem1", "LDN (B3AKY Remix)", "Lily Allen", duration = 190),
                video("loop1", "LDN (1 Hour Loop)", "Lily Allen", duration = 3600),
            )
        val picked =
            YouTube.VideoCounterpartMatcher.pickBestVideoCandidate(
                candidates = candidates,
                expectedTitle = "LDN",
                expectedArtist = "Lily Allen",
                expectedDurationSec = 190,
                excludeVideoId = "Xs181bsAgrw",
            )
        assertNull(picked)
    }
}
