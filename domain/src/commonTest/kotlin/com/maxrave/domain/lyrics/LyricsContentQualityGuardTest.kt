package com.maxrave.domain.lyrics

import com.maxrave.domain.data.model.metadata.Line
import com.maxrave.domain.data.model.metadata.Lyrics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LyricsContentQualityGuardTest {
    @Test
    fun rejectsBrokenYoutubeAsrCaptionsLikeMuzicaAndFragments() {
        val asrJunk =
            Lyrics(
                syncType = "LINE_SYNCED",
                lines =
                    listOf(
                        line("1000", "belza que"),
                        line("3000", "existe a belza que"),
                        line("6000", "min tamb passa"),
                        line("9000", "[Muzică]"),
                        line("12000", "soha"),
                        line("15000", "[Muzică]"),
                    ),
            )
        assertFalse(LyricsContentQualityGuard.isAcceptableContent(asrJunk))
        assertEquals(LyricsQuality.LEVEL_INVALID, LyricsQuality.level(asrJunk))
    }

    @Test
    fun rejectsPureInstrumentalMarkersAndStripsIsolatedHumanSubtitleCue() {
        val instrumentalOnly =
            Lyrics(
                syncType = "LINE_SYNCED",
                lines =
                    listOf(
                        line("1000", "[Instrumental]"),
                        line("5000", "♫"),
                    ),
            )
        assertEquals(LyricsQuality.LEVEL_INVALID, LyricsQuality.level(instrumentalOnly))

        val humanSubtitlesWithIntroCue =
            Lyrics(
                syncType = "LINE_SYNCED",
                lines =
                    listOf(
                        line("1000", "[Music]"),
                        line("5000", "In the morning when I wake up"),
                        line("9000", "And the sun is coming through the window"),
                        line("13000", "Oh you fill my lungs with sweetness"),
                        line("17000", "And you fill my head with all your light"),
                    ),
            )
        assertEquals(LyricsQuality.LEVEL_LINE_SYNCED, LyricsQuality.level(humanSubtitlesWithIntroCue))
        val stripped = LyricsContentQualityGuard.stripAsrSoundCueLines(humanSubtitlesWithIntroCue)
        assertEquals(4, stripped.lines?.size)
        assertFalse(stripped.lines!!.any { it.words == "[Music]" })
    }

    @Test
    fun preservesCjkAndShortRealLyricsWithoutFalsePositives() {
        val japaneseLyrics =
            Lyrics(
                syncType = "LINE_SYNCED",
                lines =
                    listOf(
                        line("1000", "[Music]"),
                        line("4000", "夜に駆ける君と見た景色"),
                        line("8000", "言葉にならないほど眩しくて"),
                        line("12000", "いつまでも忘れられない夜"),
                    ),
            )
        assertTrue(LyricsContentQualityGuard.isAcceptableContent(japaneseLyrics))
    }

    @Test
    fun detectsUnambiguousInstrumentalTitlesWithoutFalsePositives() {
        assertTrue(LyricsInstrumentalDetector.isExplicitlyInstrumentalTitle("Bloom (Instrumental)"))
        assertTrue(LyricsInstrumentalDetector.isExplicitlyInstrumentalTitle("Song [Off Vocal]"))
        assertTrue(LyricsInstrumentalDetector.isExplicitlyInstrumentalTitle("Garota de Ipanema - Karaoke"))
        assertTrue(LyricsInstrumentalDetector.isExplicitlyInstrumentalTitle("Sad LoFi Type Beat"))
        assertTrue(LyricsInstrumentalDetector.isExplicitlyInstrumentalTitle("Instrumental"))

        assertFalse(LyricsInstrumentalDetector.isExplicitlyInstrumentalTitle("Beat It"))
        assertFalse(LyricsInstrumentalDetector.isExplicitlyInstrumentalTitle("Heartbeat"))
        assertFalse(LyricsInstrumentalDetector.isExplicitlyInstrumentalTitle("Bloom"))
    }

    @Test
    fun matchesArtistAndTitleStrictlyAcrossTopicAndParenNoise() {
        assertTrue(LyricsMetadataMatcher.titlesMatch("Bloom (Official Video)", "Bloom"))
        assertTrue(LyricsMetadataMatcher.titlesMatch("bloom. []", "Bloom"))
        assertFalse(LyricsMetadataMatcher.titlesMatch("Window Songs", "Window Songs (Pepsi Version)"))

        assertTrue(LyricsMetadataMatcher.artistsMatch("j^p^n", "j^p^n - Topic"))
        assertFalse(LyricsMetadataMatcher.artistsMatch("j^p^n", "The Paper Kites"))
        assertTrue(LyricsMetadataMatcher.artistsMatch("dn", "Ugovhb", expectedTitleHint = "Ugovhb - GAROTA DE IPANEMA"))
    }

    @Test
    fun rejectsTaglessFragmentedAsrGarbageButPreservesRepetitiveRealChoruses() {
        val taglessAsr =
            Lyrics(
                syncType = "LINE_SYNCED",
                lines =
                    listOf(
                        line("1000", "."),
                        line("4000", "min tamb passa"),
                        line("7000", "soha"),
                        line("10000", "am"),
                        line("13000", "me f"),
                        line("16000", "de"),
                    ),
            )
        assertFalse(LyricsContentQualityGuard.isAcceptableContent(taglessAsr))
        assertEquals(LyricsQuality.LEVEL_INVALID, LyricsQuality.level(taglessAsr))

        val repetitiveChorus =
            Lyrics(
                syncType = "LINE_SYNCED",
                lines =
                    listOf(
                        line("1000", "Oh yeah"),
                        line("4000", "Oh yeah"),
                        line("7000", "Oh yeah"),
                        line("10000", "Oh yeah"),
                        line("13000", "Oh yeah"),
                    ),
            )
        assertTrue(LyricsContentQualityGuard.isAcceptableContent(repetitiveChorus))
    }

    @Test
    fun rejectsChineseAndMultilingualInstrumentalPlaceholdersAsInvalid() {
        val neteasePureMusic =
            Lyrics(
                syncType = "LINE_SYNCED",
                lines = listOf(line("5940000", "纯音乐，请欣赏")),
            )
        assertTrue(LyricsContentQualityGuard.isInstrumentalOnlyLyrics(neteasePureMusic))
        assertFalse(LyricsContentQualityGuard.isAcceptableContent(neteasePureMusic))
        assertEquals(LyricsQuality.LEVEL_INVALID, LyricsQuality.level(neteasePureMusic))

        val ptPureMusic =
            Lyrics(
                syncType = "LINE_SYNCED",
                lines = listOf(line("5940000", "Música pura, aproveite")),
            )
        assertTrue(LyricsContentQualityGuard.isInstrumentalOnlyLyrics(ptPureMusic))
        assertEquals(LyricsQuality.LEVEL_INVALID, LyricsQuality.level(ptPureMusic))

        val enNoLyrics =
            Lyrics(
                syncType = "UNSYNCED",
                lines =
                    listOf(
                        line("0", "Instrumental"),
                        line("0", "No lyrics available"),
                    ),
            )
        assertTrue(LyricsContentQualityGuard.isInstrumentalOnlyLyrics(enNoLyrics))
        assertEquals(LyricsQuality.LEVEL_INVALID, LyricsQuality.level(enNoLyrics))
    }

    @Test
    fun detectsTruncatedLyricsEndingComparedToVerifiedReference() {
        val fullReference =
            Lyrics(
                syncType = "UNSYNCED",
                lines =
                    List(16) { idx ->
                        when (idx) {
                            14 -> line("0", "Final bridge leading home tonight")
                            15 -> line("0", "We shine into the morning light")
                            else -> line("0", "Verse line number $idx continues")
                        }
                    },
            )
        val cutCandidate =
            Lyrics(
                syncType = "LINE_SYNCED",
                lines =
                    List(8) { idx ->
                        line((idx * 4000).toString(), "Verse line number $idx continues")
                    },
            )
        assertTrue(LyricsContentQualityGuard.isSignificantlyTruncatedAgainstReference(cutCandidate, fullReference))
        assertFalse(LyricsContentQualityGuard.isSignificantlyTruncatedAgainstReference(fullReference, fullReference))
        assertTrue(LyricsContentQualityGuard.isSyncedEndingPossiblyTruncated(cutCandidate, durationSeconds = 180))
    }

    @Test
    fun rejectsMidSongTruncatedSyncedLyrics() {
        val truncatedAt85s =
            Lyrics(
                syncType = "LINE_SYNCED",
                lines =
                    List(10) { idx ->
                        line((5_000 + idx * 8_000).toString(), "Sung verse line $idx")
                    } + listOf(line("85000", "Last line cut off mid song")),
            )
        assertTrue(
            LyricsContentQualityGuard.hasInvalidOrMismatchedSyncedTiming(
                lyrics = truncatedAt85s,
                durationSeconds = 210,
            ),
        )
    }

    private fun line(
        startMs: String,
        words: String,
    ) = Line(startTimeMs = startMs, endTimeMs = "0", syllables = null, words = words)
}
