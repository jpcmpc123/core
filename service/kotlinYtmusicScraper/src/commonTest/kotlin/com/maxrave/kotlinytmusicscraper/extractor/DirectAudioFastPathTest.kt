package com.maxrave.kotlinytmusicscraper.extractor

import com.maxrave.common.ITAG
import com.maxrave.kotlinytmusicscraper.models.MediaType
import com.maxrave.kotlinytmusicscraper.models.ResponseContext
import com.maxrave.kotlinytmusicscraper.models.Thumbnail
import com.maxrave.kotlinytmusicscraper.models.Thumbnails
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient
import com.maxrave.kotlinytmusicscraper.models.response.PlayerResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DirectAudioFastPathTest {
    private fun webRemixFormat(
        itag: Int,
        url: String? = null,
        width: Int? = null,
        contentLength: Long? = null,
    ) = PlayerResponse.StreamingData.Format(
        itag = itag,
        url = url,
        mimeType = if (width == null) "audio/webm; codecs=\"opus\"" else "video/mp4",
        bitrate = 128_000,
        width = width,
        height = width,
        contentLength = contentLength,
        quality = "tiny",
        fps = null,
        qualityLabel = null,
        averageBitrate = 128_000,
        audioQuality = "AUDIO_QUALITY_MEDIUM",
        approxDurationMs = "199000",
        audioSampleRate = 48_000,
        audioChannels = 2,
        loudnessDb = -5.0,
        lastModified = null,
        signatureCipher = null,
    )

    private fun webRemixResponse(
        videoId: String = "HzYrZoALCCA",
        status: String = "OK",
        lengthSeconds: String = "199",
        loudnessDb: Double? = -6.5,
        playbackUrl: String? = "https://music.youtube.com/api/stats/playback",
        adaptiveFormats: List<PlayerResponse.StreamingData.Format>,
        expiresInSeconds: Int = 21_540,
    ) = PlayerResponse(
        responseContext = ResponseContext(serviceTrackingParams = emptyList()),
        playabilityStatus = PlayerResponse.PlayabilityStatus(status = status, reason = null),
        playerConfig =
            loudnessDb?.let {
                PlayerResponse.PlayerConfig(
                    audioConfig =
                        PlayerResponse.PlayerConfig.AudioConfig(
                            loudnessDb = it,
                            perceptualLoudnessDb = it,
                        ),
                )
            },
        streamingData =
            PlayerResponse.StreamingData(
                hlsManifestUrl = null,
                formats = emptyList(),
                adaptiveFormats = adaptiveFormats,
                expiresInSeconds = expiresInSeconds,
            ),
        videoDetails =
            PlayerResponse.VideoDetails(
                videoId = videoId,
                title = "I Can't Handle Change",
                author = "Roar",
                channelId = "UC123",
                authorAvatar = null,
                authorSubCount = null,
                lengthSeconds = lengthSeconds,
                isLive = false,
                musicVideoType = "MUSIC_VIDEO_TYPE_ATV",
                viewCount = "1000",
                thumbnail = Thumbnails(emptyList()),
                description = null,
            ),
        playbackTracking =
            playbackUrl?.let {
                PlayerResponse.PlaybackTracking(
                    videostatsPlaybackUrl = PlayerResponse.PlaybackTracking.VideostatsPlaybackUrl(it),
                    videostatsWatchtimeUrl = PlayerResponse.PlaybackTracking.VideostatsWatchtimeUrl("$it/watch"),
                    atrUrl = PlayerResponse.PlaybackTracking.AtrUrl("$it/atr"),
                )
            },
        captions = null,
    )

    @Test
    fun visionOsClientProfileMatchesBravePipeExtractor() {
        val client = YouTubeClient.VISIONOS
        assertEquals("VISIONOS", client.clientName)
        assertEquals("1.04", client.clientVersion)
        assertEquals(101, client.xClientName)
        assertEquals("Apple", client.deviceMake)
        assertEquals("RealityDevice17,1", client.deviceModel)
        assertEquals("visionOS", client.osName)
        assertEquals("26.6.0.23O770", client.osVersion)
        assertEquals(
            "com.google.visionos.youtube/1.04(RealityDevice17,1; U; CPU visionOS 26_6_0 like Mac OS X; BR)",
            YouTubeClient.visionOsUserAgent("BR"),
        )
    }

    @Test
    fun tolerantJsonParserHandlesMissingOptionalPlayerFields() {
        val rawJson =
            """
            {
              "playabilityStatus": {"status": "OK"},
              "videoDetails": {"videoId": "eqQRPRcoIYo", "lengthSeconds": "192"},
              "streamingData": {
                "expiresInSeconds": "21540",
                "adaptiveFormats": [
                  {
                    "itag": 251,
                    "url": "https://rr1.googlevideo.com/videoplayback?itag=251&clen=3100123&dur=191.521",
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "bitrate": 132000
                  },
                  {
                    "itag": 140,
                    "url": "https://rr1.googlevideo.com/videoplayback?itag=140&clen=3050000&dur=191.540",
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                    "bitrate": 129000
                  }
                ]
              }
            }
            """.trimIndent()

        val parsed = DirectAudioFastPathParser.parsePlayerJson(rawJson)
        assertNotNull(parsed)
        assertEquals("OK", parsed.status)
        assertFalse(parsed.isLive)
        assertEquals(192, parsed.lengthSeconds)
        assertEquals(21_540, parsed.expiresInSeconds)
        assertNull(parsed.loudnessDb)
        assertEquals(2, parsed.adaptiveFormats.size)
        assertEquals(3_100_123L, parsed.adaptiveFormats[0].contentLength)
    }

    @Test
    fun mergeDirectAudioUrlsPreservesWebRemixTrackingLoudnessAndOrdersAudioTrack() {
        val webRemix =
            webRemixResponse(
                lengthSeconds = "199",
                loudnessDb = -7.25,
                playbackUrl = "https://music.youtube.com/api/stats/playback?id=web",
                adaptiveFormats =
                    listOf(
                        webRemixFormat(itag = ITAG.AUDIO_OPUS_MEDIUM, url = null, contentLength = 1_000L),
                    ),
            )
        val rawVisionOs =
            """
            {
              "playabilityStatus": {"status": "OK"},
              "videoDetails": {"videoId": "HzYrZoALCCA", "lengthSeconds": "199"},
              "streamingData": {
                "expiresInSeconds": 21540,
                "adaptiveFormats": [
                  {
                    "itag": 251,
                    "url": "https://rr1.googlevideo.com/videoplayback?itag=251&clen=2000000&dur=198.7&xtags=acont%3Ddubbed-auto%3Alang%3Dvi",
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "bitrate": 128000
                  },
                  {
                    "itag": 251,
                    "url": "https://rr1.googlevideo.com/videoplayback?itag=251&clen=3210456&dur=198.721&xtags=acont%3Doriginal%3Alang%3Den-US",
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "bitrate": 128000
                  },
                  {
                    "itag": 140,
                    "url": "https://rr1.googlevideo.com/videoplayback?itag=140&clen=3100123&dur=198.740",
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                    "bitrate": 128000
                  }
                ]
              }
            }
            """.trimIndent()
        val parsed = DirectAudioFastPathParser.parsePlayerJson(rawVisionOs)!!

        val merged = DirectAudioFastPathParser.mergeDirectAudioUrls(webRemix, parsed, preferredAudioLanguage = "pt")
        assertNotNull(merged)
        assertEquals(-7.25, merged.playerConfig?.audioConfig?.loudnessDb)
        assertEquals(
            "https://music.youtube.com/api/stats/playback?id=web",
            merged.playbackTracking?.videostatsPlaybackUrl?.baseUrl,
        )
        val opus = merged.streamingData?.adaptiveFormats?.firstOrNull { it.itag == ITAG.AUDIO_OPUS_MEDIUM }
        assertTrue(opus?.url?.contains("acont%3Doriginal") == true)
        assertEquals(3_210_456L, opus?.contentLength)
        val aac = merged.streamingData?.adaptiveFormats?.firstOrNull { it.itag == ITAG.AUDIO_AAC_MEDIUM }
        assertNotNull(aac?.url)
    }

    @Test
    fun mergeRejectsDurationMismatchLiveAndRefusedResponses() {
        val webRemix =
            webRemixResponse(
                lengthSeconds = "199",
                adaptiveFormats = listOf(webRemixFormat(itag = ITAG.AUDIO_OPUS_MEDIUM, url = null)),
            )
        val badDur =
            DirectAudioFastPathParser.parsePlayerJson(
                """
                {
                  "playabilityStatus": {"status": "OK"},
                  "videoDetails": {"lengthSeconds": "199"},
                  "streamingData": {
                    "adaptiveFormats": [
                      {"itag": 251, "url": "https://rr1.googlevideo.com/videoplayback?itag=251&dur=245.5", "mimeType": "audio/webm"}
                    ]
                  }
                }
                """.trimIndent(),
            )!!
        val refused =
            DirectAudioFastPathParser.parsePlayerJson(
                """
                {
                  "playabilityStatus": {"status": "LOGIN_REQUIRED", "reason": "Sign in"},
                  "streamingData": {
                    "adaptiveFormats": [
                      {"itag": 251, "url": "https://rr1.googlevideo.com/videoplayback?itag=251&dur=199.0", "mimeType": "audio/webm"}
                    ]
                  }
                }
                """.trimIndent(),
            )!!
        val live =
            DirectAudioFastPathParser.parsePlayerJson(
                """
                {
                  "playabilityStatus": {"status": "OK"},
                  "videoDetails": {"isLive": true},
                  "streamingData": {
                    "adaptiveFormats": [
                      {"itag": 251, "url": "https://rr1.googlevideo.com/videoplayback?itag=251&dur=199.0", "mimeType": "audio/webm"}
                    ]
                  }
                }
                """.trimIndent(),
            )!!

        assertNull(DirectAudioFastPathParser.mergeDirectAudioUrls(webRemix, badDur))
        assertNull(DirectAudioFastPathParser.mergeDirectAudioUrls(webRemix, refused))
        assertNull(DirectAudioFastPathParser.mergeDirectAudioUrls(webRemix, live))
    }

    @Test
    fun fastPathStateEnforcesTrustWindowAndTwoStrikeCooldown() {
        val state = DirectAudioFastPathState()
        val t0 = 10_000L

        assertTrue(state.isAvailable(t0))
        assertFalse(state.isTrusted(t0))

        state.markTrusted(t0)
        assertTrue(state.isTrusted(t0 + 60_000L))
        assertFalse(state.isTrusted(t0 + DirectAudioFastPathState.DEFAULT_TRUST_WINDOW_MS))

        state.recordServed("HzYrZoALCCA")
        val unrelated = state.recordStreamRejected("OTHER_ID", t0 + 70_000L)
        assertFalse(unrelated.ownedByVisionOs)
        assertFalse(unrelated.enteredCooldown)
        assertTrue(state.isTrusted(t0 + 70_000L))

        // 1st VISIONOS-owned rejection revokes trust but keeps VISIONOS available.
        val firstStrike = state.recordStreamRejected("HzYrZoALCCA", t0 + 80_000L)
        assertTrue(firstStrike.ownedByVisionOs)
        assertFalse(firstStrike.enteredCooldown)
        assertTrue(state.isAvailable(t0 + 80_000L))
        assertFalse(state.isTrusted(t0 + 80_000L))

        // Repeating the same track does not trigger a 2nd strike.
        state.recordServed("HzYrZoALCCA")
        assertFalse(state.onStreamRejected("HzYrZoALCCA", t0 + 85_000L))
        assertTrue(state.isAvailable(t0 + 85_000L))

        // 2nd distinct track within 5 min enters 3m cooldown.
        state.recordServed("SECOND_ID")
        val secondStrike = state.recordStreamRejected("SECOND_ID", t0 + 90_000L)
        assertTrue(secondStrike.ownedByVisionOs)
        assertTrue(secondStrike.enteredCooldown)
        assertFalse(state.isAvailable(t0 + 90_000L))
        assertFalse(state.isAvailable(t0 + 90_000L + DirectAudioFastPathState.DEFAULT_COOLDOWN_MS - 1L))
        assertTrue(state.isAvailable(t0 + 90_000L + DirectAudioFastPathState.DEFAULT_COOLDOWN_MS))

        state.markFailedOrRejected(t0 + 2_000_000L)
        assertFalse(state.isAvailable(t0 + 2_000_001L))
        state.clear()
        assertTrue(state.isAvailable(t0 + 2_000_001L))
    }

    @Test
    fun buildStandalonePlayerResponseExtractsVideoDetailsLoudnessAndEnforcesDuration() {
        val raw =
            """
            {
              "playabilityStatus": { "status": "OK" },
              "playerConfig": {
                "audioConfig": { "loudnessDb": -7.42 }
              },
              "videoDetails": {
                "videoId": "HzYrZoALCCA",
                "title": "Test Track",
                "author": "Artist - Topic",
                "channelId": "UC123456",
                "lengthSeconds": "214",
                "isLiveContent": false,
                "musicVideoType": "MUSIC_VIDEO_TYPE_ATV",
                "thumbnail": {
                  "thumbnails": [
                    { "url": "https://i.ytimg.com/vi/HzYrZoALCCA/hqdefault.jpg", "width": 480, "height": 360 }
                  ]
                }
              },
              "streamingData": {
                "expiresInSeconds": "21540",
                "adaptiveFormats": [
                  {
                    "itag": 251,
                    "url": "https://rr3---sn-example.googlevideo.com/videoplayback?itag=251&dur=214.000&clen=3456789",
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "bitrate": 132000,
                    "contentLength": "3456789"
                  }
                ]
              }
            }
            """.trimIndent()

        val parsed = DirectAudioFastPathParser.parsePlayerJson(raw)
        assertNotNull(parsed)

        val standalone =
            DirectAudioFastPathParser.buildStandalonePlayerResponse(
                videoId = "HzYrZoALCCA",
                directResponse = parsed,
                expectedDurationSec = 214,
            )
        assertNotNull(standalone)
        assertEquals("OK", standalone.playabilityStatus.status)
        assertEquals("Test Track", standalone.videoDetails?.title)
        assertEquals("Artist - Topic", standalone.videoDetails?.author)
        assertEquals("214", standalone.videoDetails?.lengthSeconds)
        // VISIONOS (-14 LUFS) is standardized to YouTube Music's -7 LUFS scale (-7.42 - 7.0 = -14.42).
        assertEquals(-14.42, standalone.playerConfig?.audioConfig?.loudnessDb!!, 1e-6)
        assertNull(standalone.playbackTracking)
        assertEquals(1, standalone.streamingData?.adaptiveFormats?.size)
        assertEquals(ITAG.AUDIO_OPUS_MEDIUM, standalone.streamingData?.adaptiveFormats?.first()?.itag)

        // Mismatched expectedDurationSec (e.g., 30s preview when DB expects 214s) must be rejected.
        val rawPreview = raw.replace("dur=214.000", "dur=30.000")
        val parsedPreview = DirectAudioFastPathParser.parsePlayerJson(rawPreview)!!
        val rejected =
            DirectAudioFastPathParser.buildStandalonePlayerResponse(
                videoId = "HzYrZoALCCA",
                directResponse = parsedPreview,
                expectedDurationSec = 214,
            )
        assertNull(rejected)
    }

    @Test
    fun classifyMediaTypeProtectsFastPath4By3ThumbnailsWhileHonoringExplicitVideos() {
        val song4By3NoType =
            PlayerResponse.VideoDetails(
                videoId = "id1",
                title = "Song",
                author = "Some Artist",
                channelId = "UC1",
                authorAvatar = null,
                authorSubCount = null,
                lengthSeconds = "180",
                isLive = false,
                musicVideoType = null,
                viewCount = null,
                thumbnail = Thumbnails(listOf(Thumbnail("https://i.ytimg.com/vi/id1/hqdefault.jpg", 480, 360))),
                description = null,
            )
        // Standard path classifies non-square as Video unless ATV, whereas fast path avoids false Video downgrade.
        assertEquals(MediaType.Video, classifyMediaType(song4By3NoType, isDirectFastPath = false))
        assertEquals(MediaType.Song, classifyMediaType(song4By3NoType, isDirectFastPath = true))

        // Topic channel is always treated as Song on fast path.
        val topic4By3 = song4By3NoType.copy(author = "Artist - Topic")
        assertEquals(MediaType.Song, classifyMediaType(topic4By3, isDirectFastPath = true))

        // Explicit OMV or UGC stays Video even on fast path (unless Topic or square thumbnail).
        assertEquals(
            MediaType.Video,
            classifyMediaType(
                song4By3NoType,
                isDirectFastPath = true,
                knownMusicVideoType = "MUSIC_VIDEO_TYPE_OMV",
            ),
        )
        assertEquals(
            MediaType.Video,
            classifyMediaType(
                song4By3NoType.copy(musicVideoType = "MUSIC_VIDEO_TYPE_UGC"),
                isDirectFastPath = true,
            ),
        )
        // Explicit ATV stays Song even when fast path is off.
        assertEquals(
            MediaType.Song,
            classifyMediaType(
                song4By3NoType,
                isDirectFastPath = false,
                knownMusicVideoType = "MUSIC_VIDEO_TYPE_ATV",
            ),
        )
    }

    @Test
    fun perTrackPlayabilityRefusalsAreClassifiedSeparatelyFromClientErrors() {
        assertTrue(DirectAudioFastPathState.isPerTrackPlayabilityRefusal("UNPLAYABLE"))
        assertTrue(DirectAudioFastPathState.isPerTrackPlayabilityRefusal("login_required"))
        assertTrue(DirectAudioFastPathState.isPerTrackPlayabilityRefusal("CONTENT_CHECK_REQUIRED"))
        assertTrue(DirectAudioFastPathState.isPerTrackPlayabilityRefusal("AGE_VERIFICATION_REQUIRED"))
        assertTrue(DirectAudioFastPathState.isPerTrackPlayabilityRefusal("LIVE_STREAM_OFFLINE"))

        assertFalse(DirectAudioFastPathState.isPerTrackPlayabilityRefusal("ERROR"))
        assertFalse(DirectAudioFastPathState.isPerTrackPlayabilityRefusal("OK"))
        assertFalse(DirectAudioFastPathState.isPerTrackPlayabilityRefusal(null))
    }

    @Test
    fun singleTransportFailureDoesNotCooldownUntilThresholdAndResetsOnSuccess() {
        val state = DirectAudioFastPathState()
        val t0 = 50_000L

        // Isolated 4G timeouts leave VISIONOS available until 3 consecutive failures.
        assertFalse(state.recordTransportFailure(t0))
        assertTrue(state.isAvailable(t0 + 1_000L))
        assertFalse(state.recordTransportFailure(t0 + 500L))
        assertTrue(state.isAvailable(t0 + 1_000L))

        // Successful serve resets consecutive counter.
        state.recordServed("HzYrZoALCCA")
        assertFalse(state.recordTransportFailure(t0 + 2_000L))
        assertFalse(state.recordTransportFailure(t0 + 3_000L))
        assertTrue(state.isAvailable(t0 + 3_500L))

        // Third consecutive transport failure enters short 3-minute transport cooldown (not 15m).
        assertTrue(state.recordTransportFailure(t0 + 4_000L))
        assertFalse(state.isAvailable(t0 + 5_000L))
        assertFalse(state.isAvailable(t0 + 4_000L + DirectAudioFastPathState.DEFAULT_TRANSPORT_COOLDOWN_MS - 1L))
        assertTrue(state.isAvailable(t0 + 4_000L + DirectAudioFastPathState.DEFAULT_TRANSPORT_COOLDOWN_MS))

        // Real rejection still triggers full 15-minute cooldown immediately.
        state.markFailedOrRejected(t0 + 300_000L)
        assertFalse(state.isAvailable(t0 + 300_000L + DirectAudioFastPathState.DEFAULT_COOLDOWN_MS - 1L))
        assertTrue(state.isAvailable(t0 + 300_000L + DirectAudioFastPathState.DEFAULT_COOLDOWN_MS))
    }

    @Test
    fun offlineNetworkErrorsAreDetectedAcrossCauseChain() {
        assertTrue(
            DirectAudioFastPathState.isOfflineNetworkError(
                RuntimeException("wrapper", IllegalStateException("Unable to resolve host \"youtubei.googleapis.com\": No address associated with hostname")),
            ),
        )
        assertTrue(
            DirectAudioFastPathState.isOfflineNetworkError(
                IllegalStateException("Network is unreachable"),
            ),
        )
        assertFalse(
            DirectAudioFastPathState.isOfflineNetworkError(
                IllegalStateException("HTTP 403 Forbidden"),
            ),
        )
        assertFalse(DirectAudioFastPathState.isOfflineNetworkError(null))
    }

    @Test
    fun transientNetworkErrorsMatchTimeoutsAndSocketsButNotHttp403() {
        assertTrue(DirectAudioFastPathState.isTransientNetworkError(IllegalStateException("Player request timed out after 10000 ms")))
        assertTrue(DirectAudioFastPathState.isTransientNetworkError(RuntimeException("failed to connect to www.youtube.com after 10000ms")))
        assertTrue(DirectAudioFastPathState.isTransientNetworkError(IllegalStateException("Unable to resolve host \"music.youtube.com\"")))
        assertFalse(DirectAudioFastPathState.isTransientNetworkError(IllegalStateException("HTTP 403 Forbidden")))
        assertFalse(DirectAudioFastPathState.isTransientNetworkError(IllegalStateException("UNPLAYABLE: This video is not available")))
        assertFalse(DirectAudioFastPathState.isTransientNetworkError(null))
    }

    @Test
    fun buildStandalonePlayerResponseKeepsNonDrcOpus251AndItsMetadataWhenDrcAppearsFirst() {
        val rawJson =
            """
            {
              "playabilityStatus": {"status": "OK"},
              "videoDetails": {"videoId": "drcTest01", "title": "Track", "lengthSeconds": "200"},
              "streamingData": {
                "expiresInSeconds": 21540,
                "adaptiveFormats": [
                  {
                    "itag": 251,
                    "url": "https://rr1.googlevideo.com/videoplayback?itag=251&clen=2100000&dur=200.0&xtags=acont%3Doriginal%3Adrc%3D1%3Alang%3Den",
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "bitrate": 135000,
                    "isDrc": true
                  },
                  {
                    "itag": 251,
                    "url": "https://rr1.googlevideo.com/videoplayback?itag=251&clen=3400000&dur=200.0&xtags=acont%3Doriginal%3Alang%3Den",
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "bitrate": 148000,
                    "isDrc": false
                  }
                ]
              }
            }
            """.trimIndent()
        val parsed = assertNotNull(DirectAudioFastPathParser.parsePlayerJson(rawJson))
        val built = assertNotNull(DirectAudioFastPathParser.buildStandalonePlayerResponse("drcTest01", parsed))
        val first251 = built.streamingData!!.adaptiveFormats.first { it.itag == ITAG.AUDIO_OPUS_MEDIUM }
        assertFalse(first251.isDrcAudio)
        assertEquals(3_400_000L, first251.contentLength)
        assertEquals(148_000, first251.bitrate)
    }

    @Test
    fun perTrackContentErrorsAreRecognizedWithoutAffectingHttpOrNetworkErrors() {
        assertTrue(DirectAudioFastPathState.isPerTrackContentError(IllegalStateException("Got error: \"This video is not available\"")))
        assertTrue(DirectAudioFastPathState.isPerTrackContentError(IllegalStateException("O vídeo não está disponível")))
        assertTrue(DirectAudioFastPathState.isPerTrackContentError(IllegalStateException("Got error UNPLAYABLE: Private video")))
        assertFalse(DirectAudioFastPathState.isPerTrackContentError(IllegalStateException("HTTP 403 Forbidden")))
        assertFalse(DirectAudioFastPathState.isPerTrackContentError(IllegalStateException("Socket timeout")))
        assertFalse(DirectAudioFastPathState.isPerTrackContentError(null))
    }

    @Test
    fun definitiveContentUnavailableOnlyMatchesNonRecoverableUnplayableReasons() {
        assertTrue(DirectAudioFastPathState.isDefinitiveContentUnavailable("UNPLAYABLE", "O vídeo não está disponível"))
        assertTrue(DirectAudioFastPathState.isDefinitiveContentUnavailable("ERROR", "Este vídeo não está disponível"))
        assertTrue(DirectAudioFastPathState.isDefinitiveContentUnavailable("UNPLAYABLE", "This video is not available"))
        assertTrue(DirectAudioFastPathState.isDefinitiveContentUnavailable("UNPLAYABLE", "Private video"))
        assertFalse(DirectAudioFastPathState.isDefinitiveContentUnavailable("LOGIN_REQUIRED", "Sign in to confirm your age"))
        assertFalse(DirectAudioFastPathState.isDefinitiveContentUnavailable("UNPLAYABLE", "Sign in to confirm you're not a bot"))
        assertFalse(DirectAudioFastPathState.isDefinitiveContentUnavailable("UNPLAYABLE", "The uploader has not made this video available in your country"))
        assertFalse(DirectAudioFastPathState.isDefinitiveContentUnavailable("OK", null))
    }

    @Test
    fun botCheckDetectionAndCooldownBehavior() {
        assertTrue(
            DirectAudioFastPathState.isBotCheck(
                "LOGIN_REQUIRED",
                "Sign in to confirm you’re not a bot",
            ),
        )
        assertTrue(
            DirectAudioFastPathState.isBotCheck(
                "LOGIN_REQUIRED",
                "Faça login para confirmar que você não é um robô",
            ),
        )
        assertFalse(
            DirectAudioFastPathState.isBotCheck(
                "LOGIN_REQUIRED",
                "Sign in to confirm your age",
            ),
        )
        assertFalse(
            DirectAudioFastPathState.isBotCheck(
                "UNPLAYABLE",
                "not a bot",
            ),
        )

        val state = DirectAudioFastPathState()
        assertFalse(state.isBotCheckActive(1_000L))
        state.markBotCheck(1_000L)
        assertTrue(state.isBotCheckActive(50_000L))
        assertFalse(state.isBotCheckActive(91_000L))

        state.markBotCheck(100_000L)
        state.recordServed("vid1")
        assertFalse(state.isBotCheckActive(105_000L))
    }

    @Test
    fun combinedContentUnavailableConfirmsAcrossVisionOsAndWebRemix() {
        assertTrue(
            DirectAudioFastPathState.isCombinedContentUnavailable(
                visionOsReason = "unplayable",
                visionOsMessage = "O vídeo não está disponível",
                webStatus = "ERROR",
                webReason = "",
            ),
        )
        assertFalse(
            DirectAudioFastPathState.isCombinedContentUnavailable(
                visionOsReason = "unplayable",
                visionOsMessage = "O vídeo não está disponível",
                webStatus = "LOGIN_REQUIRED",
                webReason = "Sign in to confirm your age",
            ),
        )
        assertFalse(
            DirectAudioFastPathState.isCombinedContentUnavailable(
                visionOsReason = "login_required",
                visionOsMessage = "Sign in to confirm you're not a bot",
                webStatus = "UNPLAYABLE",
                webReason = null,
            ),
        )
    }

    @Test
    fun combinedAgeRestrictedShortCircuitsWithoutBreakingBotCheckOrWebOk() {
        assertTrue(DirectAudioFastPathState.isAgeRestricted("LOGIN_REQUIRED", "Sign in to confirm your age"))
        assertTrue(DirectAudioFastPathState.isAgeRestricted("LOGIN_REQUIRED", "This age-restricted video cannot be watched anonymously"))
        assertFalse(DirectAudioFastPathState.isAgeRestricted("LOGIN_REQUIRED", "Sign in to confirm you're not a bot"))
        assertFalse(DirectAudioFastPathState.isAgeRestricted("OK", "Sign in to confirm your age"))

        // Both VISIONOS and authenticated WEB_REMIX report LOGIN_REQUIRED for age-restricted track
        assertTrue(
            DirectAudioFastPathState.isCombinedAgeRestricted(
                visionOsReason = "login_required",
                visionOsMessage = "Sign in to confirm your age",
                webStatus = "LOGIN_REQUIRED",
                webReason = "Sign in to confirm your age",
            ),
        )
        // VISIONOS in cooldown (null) + authenticated WEB_REMIX reports age-restriction
        assertTrue(
            DirectAudioFastPathState.isCombinedAgeRestricted(
                visionOsReason = null,
                visionOsMessage = null,
                webStatus = "LOGIN_REQUIRED",
                webReason = "Sign in to confirm your age",
            ),
        )
        // Bot check must never trigger age-restricted short-circuit
        assertFalse(
            DirectAudioFastPathState.isCombinedAgeRestricted(
                visionOsReason = "login_required",
                visionOsMessage = "Sign in to confirm you're not a bot",
                webStatus = "LOGIN_REQUIRED",
                webReason = "Sign in to confirm you're not a bot",
            ),
        )
        // If authenticated WEB_REMIX returned OK, do not short-circuit
        assertFalse(
            DirectAudioFastPathState.isCombinedAgeRestricted(
                visionOsReason = "login_required",
                visionOsMessage = "Sign in to confirm your age",
                webStatus = "OK",
                webReason = null,
            ),
        )
        // Extractor age-restricted messages produce definitive refusal reasons
        assertNotNull(
            DirectAudioFastPathState.isDefinitiveExtractorUnavailable(
                IllegalStateException("This age-restricted video cannot be watched anonymously"),
            ),
        )
        assertNotNull(
            DirectAudioFastPathState.isDefinitiveExtractorUnavailable(
                IllegalStateException("Got error LOGIN_REQUIRED: \"Sign in to confirm your age\""),
            ),
        )
        // Generic unavailable must not be classified as explicit private/removed (COPPA tracks with web=OK)
        assertFalse(DirectAudioFastPathState.isExplicitPrivateOrRemovedReason("This video is not available"))
        assertFalse(DirectAudioFastPathState.isExplicitPrivateOrRemovedReason("Video unavailable"))
        assertFalse(DirectAudioFastPathState.isExplicitPrivateOrRemovedReason("O vídeo não está disponível"))
        assertFalse(DirectAudioFastPathState.isExplicitPrivateOrRemovedReason("Sign in to confirm you're not a bot"))
        assertTrue(DirectAudioFastPathState.isExplicitPrivateOrRemovedReason("Private video"))
        assertTrue(DirectAudioFastPathState.isExplicitPrivateOrRemovedReason("This video has been removed"))
        assertTrue(DirectAudioFastPathState.isExplicitPrivateOrRemovedReason("Blocked due to copyright claim"))
        // Authenticated permanent LOGIN_REQUIRED refusals vs expired cookie / bot check
        assertTrue(DirectAudioFastPathState.isAgeRestricted("LOGIN_REQUIRED", "This video may be inappropriate for some users."))
        assertTrue(DirectAudioFastPathState.isAuthenticatedPermanentLoginRefusal("LOGIN_REQUIRED", "This video is private"))
        assertTrue(DirectAudioFastPathState.isAuthenticatedPermanentLoginRefusal("LOGIN_REQUIRED", "Sign in to confirm your age"))
        assertTrue(DirectAudioFastPathState.isAuthenticatedPermanentLoginRefusal("LOGIN_REQUIRED", "This video may be inappropriate for some users."))
        assertFalse(DirectAudioFastPathState.isAuthenticatedPermanentLoginRefusal("LOGIN_REQUIRED", "Sign in to confirm you're not a bot"))
        assertFalse(DirectAudioFastPathState.isAuthenticatedPermanentLoginRefusal("LOGIN_REQUIRED", "Please sign in"))
        assertFalse(DirectAudioFastPathState.isAuthenticatedPermanentLoginRefusal("LOGIN_REQUIRED", null))
        assertFalse(DirectAudioFastPathState.isAuthenticatedPermanentLoginRefusal("OK", "This video is private"))
    }

    @Test
    fun streamHealthRegistryTracksUnavailableTracksAndBotCheckTtl() {
        StreamHealthRegistry.clear()
        val start = 1_000_000L
        StreamHealthRegistry.markDefinitiveUnavailable("Videoabc123", nowMs = start)
        assertTrue(StreamHealthRegistry.isDefinitiveUnavailable("abc123", nowMs = start + 60_000L))
        assertFalse(StreamHealthRegistry.isDefinitiveUnavailable("abc123", nowMs = start + 31 * 60_000L))

        StreamHealthRegistry.markBotCheck(nowMs = start)
        assertTrue(StreamHealthRegistry.isBotCheckActive(nowMs = start + 30_000L))
        assertFalse(StreamHealthRegistry.isBotCheckActive(nowMs = start + 95_000L))
        StreamHealthRegistry.clear()
    }

    @Test
    fun rejectionCooldownBacksOffAndIsCapped() {
        val min = 60_000L
        val state = DirectAudioFastPathState()
        var now = 0L
        state.markFailedOrRejected(now) // 1st: 3m
        assertFalse(state.isAvailable(now + 3 * min - 1))
        assertTrue(state.isAvailable(now + 3 * min))
        now += 3 * min
        state.markFailedOrRejected(now) // 2nd: 10m
        assertFalse(state.isAvailable(now + 10 * min - 1))
        assertTrue(state.isAvailable(now + 10 * min))
        now += 10 * min
        state.markFailedOrRejected(now) // 3rd: 30m
        assertFalse(state.isAvailable(now + 30 * min - 1))
        assertTrue(state.isAvailable(now + 30 * min))
        now += 30 * min
        state.markFailedOrRejected(now) // capped at 30m
        assertFalse(state.isAvailable(now + 30 * min - 1))
        assertTrue(state.isAvailable(now + 30 * min))
    }

    @Test
    fun headProbeAloneDoesNotErasePendingStrikeOrBackoffUntilPlaybackConfirmed() {
        val min = 60_000L
        val state = DirectAudioFastPathState()

        // 1st rejection on track1, followed by head=ok (markTrusted) on track2 WITHOUT confirmed playback:
        // a 2nd rejection on track2 inside the 5-min window MUST trigger the 3m global cooldown.
        state.recordServed("track1")
        assertFalse(state.onStreamRejected("track1", 0L))
        assertTrue(state.isAvailable(0L))
        assertFalse(state.isTrusted(0L))

        state.markTrusted(10_000L) // head=ok on track2
        assertFalse(state.isTrusted(10_000L)) // must NOT re-enable head=skip while strike is pending
        state.recordServed("track2")
        assertTrue(state.onStreamRejected("track2", 20_000L)) // 2nd distinct track -> 3m cooldown!
        assertFalse(state.isAvailable(20_000L + 3 * min - 1))
        assertTrue(state.isAvailable(20_000L + 3 * min))
    }

    @Test
    fun confirmPlaybackResetsStrikeAndBackoffOnlyForVisionOsServedTracks() {
        val min = 60_000L
        val state = DirectAudioFastPathState()
        state.markFailedOrRejected(0L) // 1st: 3m
        state.markFailedOrRejected(3 * min) // 2nd: 10m
        val at = 13 * min

        // Unowned (cached or BravePipe) track cannot reset VISIONOS backoff or pending strike.
        assertFalse(state.confirmPlayback("cachedTrack", at))
        assertFalse(state.recordHeadRejected("track1", at + 1_000L))
        assertFalse(state.confirmPlayback("braveTrack", at + 2_000L))
        assertFalse(state.isTrusted(at + 2_000L))

        // Real playback confirmed for a track actually served by VISIONOS resets strike & backoff.
        state.recordServed("visionTrack")
        assertTrue(state.confirmPlayback("visionTrack", at + 5_000L))
        assertTrue(state.isTrusted(at + 6_000L))
        state.markFailedOrRejected(at + 10_000L)
        assertTrue(state.isAvailable(at + 10_000L + 3 * min)) // reset back to 3m
    }

    @Test
    fun directFallbackClientHealthPreventsWebCreatorLoopWithoutCoolingDownTvHtml5() {
        val health = DirectFallbackClientHealth(webCreatorCooldownMs = 90_000L)
        val start = 1_000_000L

        health.recordServed("x4QGG5qgkTI", "WEB_CREATOR")
        assertEquals("WEB_CREATOR", health.recordRejected("x4QGG5qgkTI", start))
        // Immediate skip on retry of same track AND short global cooldown on WEB_CREATOR.
        assertTrue(health.isClientBlocked("WEB_CREATOR", "x4QGG5qgkTI", start + 1_000L))
        assertTrue(health.isClientBlocked("WEB_CREATOR", "otherTrack", start + 30_000L))
        assertFalse(health.isClientBlocked("WEB_CREATOR", "otherTrack", start + 91_000L))
        // Same track remains skipped until confirmed or cleared.
        assertTrue(health.isClientBlocked("WEB_CREATOR", "x4QGG5qgkTI", start + 95_000L))

        // TVHTML5 / TVHTML5_DOWNGRADED must NEVER enter global cooldown for other tracks.
        health.recordServed("coppaTrack1", "TVHTML5")
        assertEquals("TVHTML5", health.recordRejected("coppaTrack1", start + 2_000L))
        assertTrue(health.isClientBlocked("TVHTML5", "coppaTrack1", start + 3_000L))
        assertFalse(health.isClientBlocked("TVHTML5", "coppaTrack2", start + 3_000L))

        health.clear()
        assertFalse(health.isClientBlocked("WEB_CREATOR", "x4QGG5qgkTI", start + 10_000L))
        assertFalse(health.isClientBlocked("TVHTML5", "coppaTrack1", start + 10_000L))
    }

    @Test
    fun clearResetsRejectionBackoff() {
        val min = 60_000L
        val state = DirectAudioFastPathState()
        state.markFailedOrRejected(0L)
        state.markFailedOrRejected(3 * min)
        state.clear() // network switch / sign-in change
        state.markFailedOrRejected(100 * min)
        assertTrue(state.isAvailable(103 * min))
    }

    @Test
    fun streamRejectionOfDistinctTracksBacksOff() {
        val min = 60_000L
        val state = DirectAudioFastPathState()
        state.recordServed("a")
        state.recordServed("b")
        assertFalse(state.onStreamRejected("a", 0L)) // 1st strike: keep available
        assertTrue(state.isAvailable(0L))
        assertTrue(state.onStreamRejected("b", 1 * min)) // 2nd distinct track: 3m cooldown
        assertFalse(state.isAvailable(1 * min + 3 * min - 1))
        assertTrue(state.isAvailable(1 * min + 3 * min))

        state.recordServed("c")
        state.recordServed("d")
        assertFalse(state.onStreamRejected("c", 5 * min)) // 1st strike of next cycle
        assertTrue(state.onStreamRejected("d", 6 * min)) // 2nd cycle: 10m cooldown
        assertFalse(state.isAvailable(6 * min + 10 * min - 1))
        assertTrue(state.isAvailable(6 * min + 10 * min))
    }

    @Test
    fun headRejectionExpiresAfterStrikeWindow() {
        val min = 60_000L
        val state = DirectAudioFastPathState()
        assertFalse(state.recordHeadRejected("track1", 0L))
        assertTrue(state.isAvailable(0L))
        // After > 5m strike window, a different track is again only a 1st strike.
        assertFalse(state.recordHeadRejected("track2", 5 * min + 1))
        assertTrue(state.isAvailable(5 * min + 1))
    }

    @Test
    fun pickHeadProbeUrlPrefersRequestedItagAndHighQualityOrderOverItag250() {
        val streams =
            listOf(
                250 to "https://rr1.googlevideo.com/videoplayback?itag=250",
                140 to "https://rr1.googlevideo.com/videoplayback?itag=140",
                251 to "https://rr1.googlevideo.com/videoplayback?itag=251",
            )
        // Without explicit preferredItag, AUDIO_PROBE_ORDER picks 251 before 140 and 250.
        assertEquals(
            "https://rr1.googlevideo.com/videoplayback?itag=251",
            DirectAudioFastPathParser.pickHeadProbeUrl(streams, preferredAudioLanguage = null),
        )
        // Explicit preferredItag=140 probes 140 directly.
        assertEquals(
            "https://rr1.googlevideo.com/videoplayback?itag=140",
            DirectAudioFastPathParser.pickHeadProbeUrl(streams, preferredAudioLanguage = null, preferredItag = 140),
        )
        // Explicit high-quality twin fallback (774 -> 141) when present.
        val premiumStreams =
            listOf(
                250 to "https://rr1.googlevideo.com/videoplayback?itag=250",
                141 to "https://rr1.googlevideo.com/videoplayback?itag=141",
                251 to "https://rr1.googlevideo.com/videoplayback?itag=251",
            )
        assertEquals(
            "https://rr1.googlevideo.com/videoplayback?itag=141",
            DirectAudioFastPathParser.pickHeadProbeUrl(premiumStreams, preferredAudioLanguage = null, preferredItag = 774),
        )
    }
}
