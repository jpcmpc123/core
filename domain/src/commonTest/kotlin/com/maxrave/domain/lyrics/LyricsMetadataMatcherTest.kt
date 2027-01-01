package com.maxrave.domain.lyrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LyricsMetadataMatcherTest {
    @Test
    fun rejectsStudioSyncForLiveRecordingAndAllowsMatchingLiveCut() {
        assertFalse(
            LyricsMetadataMatcher.editionsCompatibleForSync(
                expectedTitle = "Flor De Lis (Ao Vivo)",
                candidateTitle = "Flor De Lis",
                candidateAlbum = "Luz",
            ),
        )
        assertTrue(
            LyricsMetadataMatcher.editionsCompatibleForSync(
                expectedTitle = "Flor De Lis (Ao Vivo)",
                candidateTitle = "Flor De Lis - Ao Vivo",
                candidateAlbum = "Emílio Santiago Ao Vivo",
            ),
        )
    }

    @Test
    fun rejectsRemixSlowedAndAcousticCrossMatchesWithoutFalsePositiveOnSongTitles() {
        assertFalse(
            LyricsMetadataMatcher.editionsCompatibleForSync(
                expectedTitle = "Midnight City (Slowed + Reverb)",
                candidateTitle = "Midnight City",
            ),
        )
        assertFalse(
            LyricsMetadataMatcher.editionsCompatibleForSync(
                expectedTitle = "Blinding Lights",
                candidateTitle = "Blinding Lights (Acoustic)",
            ),
        )
        // Normal song titles containing words like "Live" must not be treated as a live recording tag.
        assertEquals(emptySet(), LyricsMetadataMatcher.extractEditionTags("Live Wire"))
        assertTrue(
            LyricsMetadataMatcher.editionsCompatibleForSync(
                expectedTitle = "Live Wire",
                candidateTitle = "Live Wire",
            ),
        )
    }

    @Test
    fun rejectsUgcRemixWithDifferentArtistAndDuration() {
        assertEquals(
            TrackVariantClass.DERIVED_ALTERED,
            LyricsMetadataMatcher.classifyTrackVariant("Steven Universe - Change (B3AKY Remix)"),
        )
        assertFalse(
            LyricsMetadataMatcher.titlesMatch(
                expectedTitle = "Steven Universe - Change (B3AKY Remix)",
                candidateTitle = "Change",
            ),
        )
        assertFalse(
            LyricsMetadataMatcher.artistsMatch(
                expectedArtist = "B3AKY",
                candidateArtist = "Steven Universe",
                expectedTitleHint = "Steven Universe - Change (B3AKY Remix)",
            ),
        )
        assertFalse(
            LyricsMetadataMatcher.editionsCompatibleForSync(
                expectedTitle = "Change (B3AKY Remix)",
                candidateTitle = null,
            ),
        )
        assertFalse(
            LyricsMetadataMatcher.durationsMatch(
                expectedSeconds = 152,
                candidateSeconds = 95,
            ),
        )
    }

    @Test
    fun classifiesNoLyricsAndDerivedVariantsWithoutBlockingOfficialEditsOrNormalTitles() {
        assertEquals(TrackVariantClass.NO_LYRICS_BY_NATURE, LyricsMetadataMatcher.classifyTrackVariant("Track (Instrumental)"))
        assertEquals(TrackVariantClass.NO_LYRICS_BY_NATURE, LyricsMetadataMatcher.classifyTrackVariant("Track (Karaoke)"))
        assertEquals(TrackVariantClass.NO_LYRICS_BY_NATURE, LyricsMetadataMatcher.classifyTrackVariant("Track [Off Vocal]"))
        assertEquals(TrackVariantClass.NO_LYRICS_BY_NATURE, LyricsMetadataMatcher.classifyTrackVariant("Drake Type Beat"))
        assertEquals(TrackVariantClass.NO_LYRICS_BY_NATURE, LyricsMetadataMatcher.classifyTrackVariant("Track (Backing Track)"))
        assertEquals(TrackVariantClass.STANDARD, LyricsMetadataMatcher.classifyTrackVariant("Beat It"))

        assertEquals(TrackVariantClass.DERIVED_ALTERED, LyricsMetadataMatcher.classifyTrackVariant("Song (Slowed + Reverb)"))
        assertEquals(TrackVariantClass.DERIVED_ALTERED, LyricsMetadataMatcher.classifyTrackVariant("Song (Nightcore)"))
        assertEquals(TrackVariantClass.DERIVED_ALTERED, LyricsMetadataMatcher.classifyTrackVariant("Song (Sped Up)"))
        assertEquals(TrackVariantClass.DERIVED_ALTERED, LyricsMetadataMatcher.classifyTrackVariant("Song (DJ X Edit)"))
        assertEquals(TrackVariantClass.DERIVED_ALTERED, LyricsMetadataMatcher.classifyTrackVariant("Song [VIP Mix]"))

        // Official Radio/Single/Album/Clean/Explicit Edit MUST NOT be classified as DERIVED_ALTERED.
        assertEquals(TrackVariantClass.PERFORMANCE, LyricsMetadataMatcher.classifyTrackVariant("Song (Radio Edit)"))
        assertEquals(TrackVariantClass.STANDARD, LyricsMetadataMatcher.classifyTrackVariant("Song (Single Edit)"))
        assertEquals(TrackVariantClass.STANDARD, LyricsMetadataMatcher.classifyTrackVariant("Song (Album Edit)"))
        assertTrue(LyricsMetadataMatcher.titlesMatch("Song (Radio Edit)", "Song"))
        assertTrue(LyricsMetadataMatcher.titlesMatch("Song (Single Edit)", "Song"))
        assertTrue(
            LyricsMetadataMatcher.editionsCompatibleForSync(
                expectedTitle = "Song (Radio Edit)",
                candidateTitle = "Song",
                durationDiffSeconds = 3,
            ),
        )
        assertTrue(
            LyricsMetadataMatcher.editionsCompatibleForSync(
                expectedTitle = "Song (Single Edit)",
                candidateTitle = "Song",
                durationDiffSeconds = 2,
            ),
        )

        // Official song + feat. + Remastered within tolerance -> ACCEPT; diff > 7s -> REJECT.
        assertTrue(LyricsMetadataMatcher.titlesMatch("Bohemian Rhapsody (Remastered 2011)", "Bohemian Rhapsody"))
        assertTrue(LyricsMetadataMatcher.titlesMatch("Música (feat. Artista B)", "Musica"))
        assertTrue(LyricsMetadataMatcher.artistsMatch("Artista A, Artista B", "Artista A"))
        assertTrue(LyricsMetadataMatcher.durationsMatch(expectedSeconds = 200, candidateSeconds = 205))
        assertFalse(LyricsMetadataMatcher.durationsMatch(expectedSeconds = 200, candidateSeconds = 209))
    }
}
