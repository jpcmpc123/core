package com.maxrave.data.repository

import com.maxrave.common.ITAG
import com.maxrave.common.QUALITY
import com.maxrave.data.mediaservice.NORMALIZATION_MAX_BOOST_DB
import com.maxrave.data.mediaservice.NORMALIZATION_MIN_GAIN_DB
import com.maxrave.data.mediaservice.computeVolumeNormalization
import com.maxrave.kotlinytmusicscraper.models.response.PlayerResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StreamRepositoryAudioSelectionTest {
    private fun audioFormat(
        itag: Int,
        bitrate: Int,
        url: String,
        mimeType: String = "audio/webm; codecs=\"opus\"",
        isDrc: Boolean? = null,
    ) = PlayerResponse.StreamingData.Format(
        itag = itag,
        url = url,
        mimeType = mimeType,
        bitrate = bitrate,
        width = null,
        height = null,
        contentLength = 3_000_000L,
        quality = "tiny",
        fps = null,
        qualityLabel = null,
        averageBitrate = bitrate,
        audioQuality = "AUDIO_QUALITY_MEDIUM",
        approxDurationMs = "200000",
        audioSampleRate = if (mimeType.contains("opus")) 48_000 else 44_100,
        audioChannels = 2,
        loudnessDb = -2.0,
        lastModified = null,
        signatureCipher = null,
        isDrc = isDrc,
    )

    @Test
    fun qualityDefaultPointsToOpus251InsteadOf66kbps() {
        assertEquals("Medium - 129kps", QUALITY.defaultItem)
        assertEquals("Medium - 129kps", QUALITY.normalize(null))
        assertEquals("Medium - 129kps", QUALITY.normalize("unknown-legacy-value"))
        assertEquals(ITAG.AUDIO_OPUS_MEDIUM, QUALITY.itagOf(QUALITY.defaultItem))
        assertEquals(ITAG.AUDIO_OPUS_MEDIUM, QUALITY.itagOf(null))
    }

    @Test
    fun freeAccountAskingForHigh256PrefersOpus251NonDrcOverHigherBitrateAac140And251Drc() {
        val opus251Drc =
            audioFormat(
                itag = ITAG.AUDIO_OPUS_MEDIUM,
                bitrate = 142_000,
                url = "https://rr1.googlevideo.com/videoplayback?itag=251&dur=200.0&xtags=acont%3Doriginal%3Adrc%3D1%3Alang%3Den",
                isDrc = true,
            )
        val aac140Clean =
            audioFormat(
                itag = ITAG.AUDIO_AAC_MEDIUM,
                bitrate = 131_000,
                url = "https://rr1.googlevideo.com/videoplayback?itag=140&dur=200.0&xtags=acont%3Doriginal%3Alang%3Den",
                mimeType = "audio/mp4; codecs=\"mp4a.40.2\"",
            )
        val opus251Clean =
            audioFormat(
                itag = ITAG.AUDIO_OPUS_MEDIUM,
                bitrate = 125_000,
                url = "https://rr1.googlevideo.com/videoplayback?itag=251&dur=200.0&xtags=acont%3Doriginal%3Alang%3Den",
            )

        val chosen =
            selectBestAudioFormat(
                formats = listOf(opus251Drc, aac140Clean, opus251Clean),
                requestedItag = ITAG.AUDIO_OPUS_HIGH,
                preferredLanguage = null,
                expectedDurationSec = 200,
            )

        assertNotNull(chosen)
        assertEquals(ITAG.AUDIO_OPUS_MEDIUM, chosen.itag)
        assertFalse(chosen.isDrcAudio)
        assertEquals(opus251Clean.url, chosen.url)
    }

    @Test
    fun premiumAccountGetsRequested256NonDrc() {
        val opus251Clean =
            audioFormat(
                itag = ITAG.AUDIO_OPUS_MEDIUM,
                bitrate = 138_000,
                url = "https://rr1.googlevideo.com/videoplayback?itag=251&dur=200.0",
            )
        val opus774Clean =
            audioFormat(
                itag = ITAG.AUDIO_OPUS_HIGH,
                bitrate = 256_000,
                url = "https://rr1.googlevideo.com/videoplayback?itag=774&dur=200.0",
            )

        val chosen =
            selectBestAudioFormat(
                formats = listOf(opus251Clean, opus774Clean),
                requestedItag = ITAG.AUDIO_OPUS_HIGH,
                preferredLanguage = null,
                expectedDurationSec = 200,
            )

        assertNotNull(chosen)
        assertEquals(ITAG.AUDIO_OPUS_HIGH, chosen.itag)
    }

    @Test
    fun fallsBackToDrcOnlyWhenNoNonDrcStreamExists() {
        val opus251Drc =
            audioFormat(
                itag = ITAG.AUDIO_OPUS_MEDIUM,
                bitrate = 130_000,
                url = "https://rr1.googlevideo.com/videoplayback?itag=251&dur=200.0&xtags=drc%3D1",
                isDrc = true,
            )
        val chosen =
            selectBestAudioFormat(
                formats = listOf(opus251Drc),
                requestedItag = ITAG.AUDIO_OPUS_MEDIUM,
                preferredLanguage = null,
                expectedDurationSec = 200,
            )
        assertNotNull(chosen)
        assertTrue(chosen.isDrcAudio)
    }

    @Test
    fun computeVolumeNormalizationTargetsMinus14LufsCutOnlyAndCapsAttenuation() {
        // Hotter-than-baseline (+2.5 dB above -14 LUFS) attenuates cleanly by -2.5 dB
        val normalHot = computeVolumeNormalization(2.5f)
        assertEquals(-2.5f, normalHot.gainDb)

        // Over-hot master (+9 dB above -14 LUFS) caps cleanly at -5 dB floor
        val veryLoudTrack = computeVolumeNormalization(9.0f)
        assertEquals(-5.0f, veryLoudTrack.gainDb)

        // Extreme +15 dB caps safely at the -5 dB floor
        val cappedLoudTrack = computeVolumeNormalization(15.0f)
        assertEquals(NORMALIZATION_MIN_GAIN_DB, cappedLoudTrack.gainDb)

        // Quiet/dynamic tracks stay at exact unity (0 dB, zero blind positive boost)
        val quietTrack = computeVolumeNormalization(-2.5f)
        assertEquals(0f, quietTrack.gainDb)

        val veryQuietTrack = computeVolumeNormalization(-12.8f)
        assertEquals(NORMALIZATION_MAX_BOOST_DB, veryQuietTrack.gainDb)

        val neutralTrack = computeVolumeNormalization(0f)
        assertEquals(0f, neutralTrack.gainDb)

        val invalidTrack = computeVolumeNormalization(null)
        assertEquals(0f, invalidTrack.gainDb)
    }

    @Test
    fun tidal429CooldownUsesExponentialBackoffCappedAtOneHour() {
        assertEquals(120, computeTidal429CooldownSeconds(0))
        assertEquals(120, computeTidal429CooldownSeconds(1))
        assertEquals(600, computeTidal429CooldownSeconds(2))
        assertEquals(1800, computeTidal429CooldownSeconds(3))
        assertEquals(3600, computeTidal429CooldownSeconds(4))
        assertEquals(3600, computeTidal429CooldownSeconds(12))
    }
}

