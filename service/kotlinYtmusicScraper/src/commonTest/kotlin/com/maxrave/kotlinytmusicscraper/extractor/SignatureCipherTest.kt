package com.maxrave.kotlinytmusicscraper.extractor

import com.maxrave.kotlinytmusicscraper.models.ResponseContext
import com.maxrave.kotlinytmusicscraper.models.Thumbnails
import com.maxrave.kotlinytmusicscraper.models.response.PlayerResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SignatureCipherTest {
    private fun cipherFormat(
        itag: Int = 251,
        width: Int? = null,
        url: String? = null,
        signatureCipher: String? = null,
    ) = PlayerResponse.StreamingData.Format(
        itag = itag,
        url = url,
        mimeType = if (width == null) "audio/webm; codecs=\"opus\"" else "video/mp4",
        bitrate = 135_000,
        width = width,
        height = width,
        contentLength = null,
        quality = "tiny",
        fps = null,
        qualityLabel = null,
        averageBitrate = 135_000,
        audioQuality = "AUDIO_QUALITY_MEDIUM",
        approxDurationMs = "180000",
        audioSampleRate = 48_000,
        audioChannels = 2,
        loudnessDb = -4.0,
        lastModified = null,
        signatureCipher = signatureCipher,
    )

    private fun responseWith(
        status: String = "OK",
        formats: List<PlayerResponse.StreamingData.Format> = emptyList(),
        adaptiveFormats: List<PlayerResponse.StreamingData.Format>,
    ) = PlayerResponse(
        responseContext = ResponseContext(serviceTrackingParams = emptyList()),
        playabilityStatus = PlayerResponse.PlayabilityStatus(status = status, reason = null),
        playerConfig = null,
        streamingData =
            PlayerResponse.StreamingData(
                hlsManifestUrl = null,
                formats = formats,
                adaptiveFormats = adaptiveFormats,
                expiresInSeconds = 21_540,
            ),
        videoDetails =
            PlayerResponse.VideoDetails(
                videoId = "nEN7ofPNacM",
                title = "Restricted Song",
                author = "Artist",
                channelId = "UC123",
                authorAvatar = null,
                authorSubCount = null,
                lengthSeconds = "180",
                isLive = false,
                musicVideoType = "MUSIC_VIDEO_TYPE_ATV",
                viewCount = "1000",
                thumbnail = Thumbnails(emptyList()),
                description = null,
            ),
        playbackTracking = null,
        captions = null,
    )

    @Test
    fun applyDecodedCiphersToPlayerResponseResolvesAudioCipherAndNParameter() {
        val rawCipher =
            "s=OBFUSCATED_SIG&sp=sig&url=https%3A%2F%2Fexample.googlevideo.com%2Fvideoplayback%3Fitag%3D251%26clen%3D432109%26n%3DOBFUSCATED_N"
        val response =
            responseWith(
                adaptiveFormats =
                    listOf(
                        cipherFormat(itag = 251, signatureCipher = rawCipher),
                        cipherFormat(itag = 137, width = 1920, signatureCipher = rawCipher),
                    ),
            )

        val decoded =
            assertNotNull(
                applyDecodedCiphersToPlayerResponse(response) { signatures, nParams ->
                    assertEquals(listOf("OBFUSCATED_SIG"), signatures)
                    assertEquals(listOf("OBFUSCATED_N"), nParams)
                    DecodedCipherBatch(
                        signatures = mapOf("OBFUSCATED_SIG" to "SOLVED_SIG"),
                        nParameters = mapOf("OBFUSCATED_N" to "SOLVED_N"),
                    )
                },
            )

        val audioFormat = decoded.streamingData!!.adaptiveFormats.first { it.itag == 251 }
        val url = assertNotNull(audioFormat.url)
        assertTrue(url.contains("sig=SOLVED_SIG"))
        assertTrue(url.contains("n=SOLVED_N"))
        assertEquals(432109L, audioFormat.contentLength)
        assertNull(decoded.streamingData!!.adaptiveFormats.first { it.itag == 137 }.url)
    }

    @Test
    fun applyDecodedCiphersToPlayerResponseReturnsNullWhenDecoderFailsOrMissingAudio() {
        val rawCipher =
            "s=OBFUSCATED_SIG&sp=sig&url=https%3A%2F%2Fexample.googlevideo.com%2Fvideoplayback%3Fitag%3D251%26n%3DOBFUSCATED_N"
        val response = responseWith(adaptiveFormats = listOf(cipherFormat(itag = 251, signatureCipher = rawCipher)))

        assertNull(applyDecodedCiphersToPlayerResponse(response) { _, _ -> null })
        assertNull(
            applyDecodedCiphersToPlayerResponse(response) { _, _ ->
                DecodedCipherBatch(signatures = emptyMap(), nParameters = emptyMap())
            },
        )
        assertNull(
            applyDecodedCiphersToPlayerResponse(
                responseWith(status = "LOGIN_REQUIRED", adaptiveFormats = listOf(cipherFormat(signatureCipher = rawCipher))),
            ) { _, _ ->
                DecodedCipherBatch(
                    signatures = mapOf("OBFUSCATED_SIG" to "SOLVED_SIG"),
                    nParameters = mapOf("OBFUSCATED_N" to "SOLVED_N"),
                )
            },
        )
    }

    @Test
    fun applyDecodedCiphersToPlayerResponseDecodesNParameterOnDirectAudioUrl() {
        val directUrl = "https://example.googlevideo.com/videoplayback?itag=251&clen=123456&n=OBFUSCATED_DIRECT_N"
        val response =
            responseWith(
                adaptiveFormats =
                    listOf(
                        cipherFormat(itag = 251, url = directUrl, signatureCipher = null),
                        cipherFormat(itag = 137, width = 1920, url = directUrl, signatureCipher = null),
                    ),
            )

        val decoded =
            assertNotNull(
                applyDecodedCiphersToPlayerResponse(response) { signatures, nParams ->
                    assertEquals(emptyList(), signatures)
                    assertEquals(listOf("OBFUSCATED_DIRECT_N"), nParams)
                    DecodedCipherBatch(
                        signatures = emptyMap(),
                        nParameters = mapOf("OBFUSCATED_DIRECT_N" to "SOLVED_DIRECT_N"),
                    )
                },
            )

        val audioFormat = decoded.streamingData!!.adaptiveFormats.first { it.itag == 251 }
        val rewritten = assertNotNull(audioFormat.url)
        assertTrue(rewritten.contains("n=SOLVED_DIRECT_N"))
        assertEquals(123456L, audioFormat.contentLength)
        // Video format stays untouched
        assertEquals(directUrl, decoded.streamingData!!.adaptiveFormats.first { it.itag == 137 }.url)
    }
}
