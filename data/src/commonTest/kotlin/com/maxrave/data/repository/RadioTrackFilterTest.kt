package com.maxrave.data.repository

import com.maxrave.kotlinytmusicscraper.models.Artist
import com.maxrave.kotlinytmusicscraper.models.SongItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RadioTrackFilterTest {
    private fun song(
        id: String,
        musicVideoType: String? = "MUSIC_VIDEO_TYPE_ATV",
        explicit: Boolean = false,
        counterpart: SongItem? = null,
    ) = SongItem(
        id = id,
        title = "Title $id",
        artists = listOf(Artist(name = "Artist", id = "UC_1")),
        thumbnail = "https://img/$id.jpg",
        explicit = explicit,
        musicVideoType = musicVideoType,
        counterpart = counterpart,
    )

    @Test
    fun `preferAudioVariant swaps OMV with ATV counterpart in default mode and keeps unmapped OMV`() {
        val cleanAtvCounterpart = song("atv_1", musicVideoType = "MUSIC_VIDEO_TYPE_ATV")
        val omvWithCounterpart = song("omv_1", musicVideoType = "MUSIC_VIDEO_TYPE_OMV", counterpart = cleanAtvCounterpart)
        val ugcWithoutCounterpart = song("ugc_1", musicVideoType = "MUSIC_VIDEO_TYPE_UGC")

        val result =
            listOf(omvWithCounterpart, ugcWithoutCounterpart).preferAudioVariant(
                isRadio = true,
                radioAudioOnly = false,
                watchVideoInsteadOfPlayingAudio = false,
            )

        assertEquals(listOf("atv_1", "ugc_1"), result.map { it.id })
    }

    @Test
    fun `preferAudioVariant drops OMV and UGC without counterpart when radioAudioOnly is true`() {
        val cleanAtvCounterpart = song("atv_1", musicVideoType = "MUSIC_VIDEO_TYPE_ATV")
        val omvWithCounterpart = song("omv_1", musicVideoType = "MUSIC_VIDEO_TYPE_OMV", counterpart = cleanAtvCounterpart)
        val ugcWithoutCounterpart = song("ugc_1", musicVideoType = "MUSIC_VIDEO_TYPE_UGC")
        val atvSong = song("atv_2", musicVideoType = "MUSIC_VIDEO_TYPE_ATV")

        val result =
            listOf(omvWithCounterpart, ugcWithoutCounterpart, atvSong).preferAudioVariant(
                isRadio = true,
                radioAudioOnly = true,
                watchVideoInsteadOfPlayingAudio = false,
            )

        assertEquals(listOf("atv_1", "atv_2"), result.map { it.id })
    }

    @Test
    fun `preferAudioVariant keeps original video items if radioAudioOnly would empty entire page`() {
        val ugc1 = song("ugc_1", musicVideoType = "MUSIC_VIDEO_TYPE_UGC")
        val omv2 = song("omv_2", musicVideoType = "MUSIC_VIDEO_TYPE_OMV")

        val result =
            listOf(ugc1, omv2).preferAudioVariant(
                isRadio = true,
                radioAudioOnly = true,
                watchVideoInsteadOfPlayingAudio = false,
            )

        assertEquals(listOf("ugc_1", "omv_2"), result.map { it.id })
    }

    @Test
    fun `preferAudioVariant acts as pass-through when watchVideoInsteadOfPlayingAudio is true and radioAudioOnly is false`() {
        val cleanAtvCounterpart = song("atv_1", musicVideoType = "MUSIC_VIDEO_TYPE_ATV")
        val omvWithCounterpart = song("omv_1", musicVideoType = "MUSIC_VIDEO_TYPE_OMV", counterpart = cleanAtvCounterpart)

        val result =
            listOf(omvWithCounterpart).preferAudioVariant(
                isRadio = true,
                radioAudioOnly = false,
                watchVideoInsteadOfPlayingAudio = true,
            )

        assertEquals(listOf("omv_1"), result.map { it.id })
    }

    @Test
    fun `filterExplicit removes all explicit tracks with NO empty fallback`() {
        val explicitOnly =
            listOf(
                song("exp_1", explicit = true),
                song("exp_2", explicit = true),
            )

        val filtered = explicitOnly.filterExplicit(explicitContentEnabled = false)
        assertTrue(filtered.isEmpty(), "Expected empty list when all tracks are explicit and explicit is disabled")

        val kept = explicitOnly.filterExplicit(explicitContentEnabled = true)
        assertEquals(listOf("exp_1", "exp_2"), kept.map { it.id })
    }

    @Test
    fun `filterRadioItems swaps counterpart BEFORE explicit filtering`() {
        val explicitAtv = song("atv_exp", musicVideoType = "MUSIC_VIDEO_TYPE_ATV", explicit = true)
        val nonExplicitOmvWhoseCounterpartIsExplicit =
            song("omv_clean_label", musicVideoType = "MUSIC_VIDEO_TYPE_OMV", explicit = false, counterpart = explicitAtv)

        val cleanAtv = song("atv_clean", musicVideoType = "MUSIC_VIDEO_TYPE_ATV", explicit = false)
        val explicitOmvWithCleanCounterpart =
            song("omv_exp_label", musicVideoType = "MUSIC_VIDEO_TYPE_OMV", explicit = true, counterpart = cleanAtv)

        val result =
            listOf(nonExplicitOmvWhoseCounterpartIsExplicit, explicitOmvWithCleanCounterpart).filterRadioItems(
                isRadio = true,
                radioAudioOnly = false,
                watchVideoInsteadOfPlayingAudio = false,
                explicitContentEnabled = false,
            )

        assertEquals(listOf("atv_clean"), result.map { it.id })
    }
}
