package com.maxrave.domain.lyrics

import com.maxrave.domain.data.model.metadata.Line
import com.maxrave.domain.data.model.metadata.Lyrics
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LyricsResolverTest {
    private fun unsynced(text: String) =
        Lyrics(
            lines = listOf(Line("0", "0", words = text), Line("0", "0", words = "$text 2")),
            syncType = "UNSYNCED",
        )

    private fun lineSynced(
        text: String,
        t1: String = "1000",
        t2: String = "5000",
    ) = Lyrics(
        lines = listOf(Line("0", t1, words = text), Line("0", t2, words = "$text 2")),
        syncType = "LINE_SYNCED",
    )

    private fun richSynced(text: String) =
        Lyrics(
            lines = listOf(Line("5000", "1000", words = "<00:01.00>$text <00:02.00>word")),
            syncType = "RICH_SYNCED",
        )

    private fun request(
        videoId: String = "vid1",
        preferred: LyricsSource = LyricsSource.SIMPMUSIC,
        allowSpotify: Boolean = false,
        preferCache: Boolean = true,
        allowUpgradeScan: Boolean = true,
        userProtected: Set<Int> = emptySet(),
    ) = LyricsLookupRequest(
        videoId = videoId,
        title = "Song",
        artist = "Artist",
        durationSeconds = 180,
        preferredSource = preferred,
        allowSpotify = allowSpotify,
        preferCache = preferCache,
        allowUpgradeScan = allowUpgradeScan,
        userProtectedSignatures = userProtected,
    )

    @Test
    fun orderedSourcesIncludesAllEnabledProvidersWithPreferredFirst() {
        assertEquals(
            listOf(
                LyricsSource.LRCLIB,
                LyricsSource.PAXSENIX,
                LyricsSource.UNISON,
                LyricsSource.NETEASE,
                LyricsSource.BETTER_LYRICS,
                LyricsSource.SIMPMUSIC,
                LyricsSource.YTM_OFFICIAL,
                LyricsSource.YOUTUBE,
            ),
            LyricsResolver.orderedSources(LyricsSource.LRCLIB, allowSpotify = false),
        )
        assertEquals(
            listOf(
                LyricsSource.YTM_OFFICIAL,
                LyricsSource.LRCLIB,
                LyricsSource.PAXSENIX,
                LyricsSource.UNISON,
                LyricsSource.NETEASE,
                LyricsSource.SPOTIFY,
                LyricsSource.BETTER_LYRICS,
                LyricsSource.SIMPMUSIC,
                LyricsSource.YOUTUBE,
            ),
            LyricsResolver.orderedSources(LyricsSource.LRCLIB, allowSpotify = true, preferYtmOfficialFirst = true),
        )
        assertEquals(
            listOf(
                LyricsSource.BETTER_LYRICS,
                LyricsSource.LRCLIB,
                LyricsSource.PAXSENIX,
                LyricsSource.UNISON,
                LyricsSource.NETEASE,
                LyricsSource.SPOTIFY,
                LyricsSource.SIMPMUSIC,
                LyricsSource.YTM_OFFICIAL,
                LyricsSource.YOUTUBE,
            ),
            LyricsResolver.orderedSources(LyricsSource.BETTER_LYRICS, allowSpotify = true),
        )
    }

    @Test
    fun ytmOfficialFirstDeliversTimedLinesImmediatelyThenUpgradesToMatchingUnisonWithAttribution() =
        runBlocking {
            val attr =
                LyricsAttribution(
                    providerLabel = "Unison",
                    songUrl = "https://unison.betterlyrics.org/song/vid1",
                    contributorName = "curator42",
                    contributorUrl = "https://unison.betterlyrics.org/curator/key42",
                )
            val ytmLineSynced =
                Lyrics(
                    lines =
                        listOf(
                            Line("3000", "1000", words = "Hello dark world"),
                            Line("6000", "3500", words = "Second line shines"),
                        ),
                    syncType = "LINE_SYNCED",
                )
            val unisonRich =
                Lyrics(
                    lines =
                        listOf(
                            Line("3000", "1000", words = "<00:01.00>Hello <00:01.50>dark <00:02.00>world"),
                            Line("6000", "3500", words = "<00:03.50>Second <00:04.00>line <00:04.50>shines"),
                        ),
                    syncType = "RICH_SYNCED",
                )
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        when (source) {
                            LyricsSource.YTM_OFFICIAL -> ProviderFetchOutcome.Success(ytmLineSynced)
                            LyricsSource.UNISON -> {
                                delay(25L)
                                ProviderFetchOutcome.Success(unisonRich, attribution = attr)
                            }
                            else -> ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 200L,
                )

            val found =
                withTimeout(2_000L) {
                    resolver
                        .resolve(
                            request(preferred = LyricsSource.LRCLIB).copy(preferYtmOfficialFirst = true),
                        ).toList()
                }.filterIsInstance<LyricsResolutionEvent.Found>()

            assertEquals(listOf(LyricsSource.YTM_OFFICIAL, LyricsSource.UNISON), found.map { it.resolution.source })
            assertEquals(attr, found.last().resolution.attribution)
        }

    @Test
    fun richSyncedPrimaryShortCircuitsWithoutQueryingFallbackProviders() =
        runBlocking {
            val queried = mutableListOf<LyricsSource>()
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        queried += source
                        if (source == LyricsSource.SIMPMUSIC) {
                            ProviderFetchOutcome.Success(richSynced("Primary"))
                        } else {
                            ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 200L,
                )

            val events = withTimeout(2_000L) { resolver.resolve(request()).toList() }
            assertEquals(listOf(LyricsSource.SIMPMUSIC), queried)
            val found = events.single() as LyricsResolutionEvent.Found
            assertEquals(LyricsSource.SIMPMUSIC, found.resolution.source)
            assertEquals("RICH_SYNCED", found.resolution.lyrics.syncType)
        }

    @Test
    fun unsyncedPrimaryWaitsForPendingSyncedProvidersSoTimedLyricsStartSynced() =
        runBlocking {
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        when (source) {
                            LyricsSource.SIMPMUSIC -> ProviderFetchOutcome.Success(unsynced("Simp"))
                            LyricsSource.LRCLIB -> {
                                delay(20L)
                                ProviderFetchOutcome.Success(lineSynced("Lrclib"))
                            }
                            LyricsSource.BETTER_LYRICS -> {
                                delay(50L)
                                ProviderFetchOutcome.Success(richSynced("Better"))
                            }
                            else -> ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 300L,
                )

            val events =
                withTimeout(2_000L) {
                    resolver.resolve(request()).toList()
                }.filterIsInstance<LyricsResolutionEvent.Found>()

            assertEquals(
                listOf(LyricsSource.LRCLIB, LyricsSource.BETTER_LYRICS),
                events.map { it.resolution.source },
            )
            assertEquals("RICH_SYNCED", events.last().resolution.lyrics.syncType)
        }

    @Test
    fun ytmOfficialFirstUnsyncedDoesNotFlashBeforeSyncedProviderResolves() =
        runBlocking {
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        when (source) {
                            LyricsSource.YTM_OFFICIAL -> ProviderFetchOutcome.Success(unsynced("Official static text"))
                            LyricsSource.LRCLIB -> {
                                delay(25L)
                                ProviderFetchOutcome.Success(lineSynced("Official static text"))
                            }
                            else -> ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 300L,
                )

            val events =
                withTimeout(2_000L) {
                    resolver
                        .resolve(request(preferred = LyricsSource.LRCLIB).copy(preferYtmOfficialFirst = true))
                        .toList()
                }.filterIsInstance<LyricsResolutionEvent.Found>()

            assertEquals(listOf(LyricsSource.LRCLIB), events.map { it.resolution.source })
            assertEquals("LINE_SYNCED", events.single().resolution.lyrics.syncType)
        }

    @Test
    fun unsyncedCandidateEmitsCleanlyWhenAllSyncedProvidersHaveNoLyrics() =
        runBlocking {
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        when (source) {
                            LyricsSource.SIMPMUSIC -> ProviderFetchOutcome.Success(unsynced("Only static lyrics"))
                            else -> ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 50L,
                )

            val events =
                withTimeout(2_000L) {
                    resolver.resolve(request()).toList()
                }.filterIsInstance<LyricsResolutionEvent.Found>()

            assertEquals(listOf(LyricsSource.SIMPMUSIC), events.map { it.resolution.source })
            assertEquals("UNSYNCED", events.single().resolution.lyrics.syncType)
        }

    @Test
    fun neverDowngradesFromBetterQualityToLowerQuality() =
        runBlocking {
            val cachedRich = richSynced("Cached")
            val queried = mutableListOf<LyricsSource>()
            val resolver =
                LyricsResolver(
                    readCache = { cachedRich },
                    fetchSource = { source, _ ->
                        queried += source
                        ProviderFetchOutcome.Success(lineSynced("Downgrade"))
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 200L,
                )

            val events = withTimeout(2_000L) { resolver.resolve(request()).toList() }
            assertEquals(0, queried.size)
            val found = events.single() as LyricsResolutionEvent.Found
            assertEquals(LyricsSource.OFFLINE, found.resolution.source)
            assertEquals("RICH_SYNCED", found.resolution.lyrics.syncType)
        }

    @Test
    fun swrEmitsCacheImmediatelyAndHealsStaleCentisecondCacheOnline() =
        runBlocking {
            val staleBuggyCache = lineSynced("Line", t1 = "27012", t2 = "30005")
            val fixedOnline = lineSynced("Line", t1 = "27120", t2 = "30050")
            val resolver =
                LyricsResolver(
                    readCache = { staleBuggyCache },
                    fetchSource = { source, _ ->
                        delay(20L)
                        if (source == LyricsSource.SIMPMUSIC) {
                            ProviderFetchOutcome.Success(fixedOnline)
                        } else {
                            ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 200L,
                )

            val events =
                withTimeout(2_000L) {
                    resolver.resolve(request()).toList()
                }.filterIsInstance<LyricsResolutionEvent.Found>()

            assertEquals(2, events.size)
            assertTrue(events[0].resolution.fromCache)
            assertFalse(events[1].resolution.fromCache)
            assertEquals("27120", events[1].resolution.lyrics.lines?.first()?.startTimeMs)
        }

    @Test
    fun userProtectedCacheIsNeverOverwrittenOrUpgraded() =
        runBlocking {
            val userLyrics = unsynced("My hand-typed lyrics")
            val userSig = LyricsQuality.contentSignature(userLyrics)
            val queried = mutableListOf<LyricsSource>()
            val resolver =
                LyricsResolver(
                    readCache = { userLyrics },
                    fetchSource = { source, _ ->
                        queried += source
                        ProviderFetchOutcome.Success(richSynced("Better"))
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 200L,
                )

            val events =
                withTimeout(2_000L) {
                    resolver.resolve(request(userProtected = setOf(userSig))).toList()
                }
            assertTrue(queried.isEmpty())
            val found = events.single() as LyricsResolutionEvent.Found
            assertTrue(found.resolution.isUserProtected)
        }

    @Test
    fun hedgedRequestDeliversFallbackBeforeSlowPrimaryTimesOut() =
        runBlocking {
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        if (source == LyricsSource.SIMPMUSIC) {
                            delay(800L)
                            ProviderFetchOutcome.DefinitiveNotFound
                        } else if (source == LyricsSource.BETTER_LYRICS) {
                            delay(10L)
                            ProviderFetchOutcome.Success(richSynced("Fast hedge"))
                        } else {
                            ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 400L,
                    hedgeDelayMs = 40L,
                )

            val events = withTimeout(1_000L) { resolver.resolve(request()).toList() }
            val found = events.single() as LyricsResolutionEvent.Found
            assertEquals(LyricsSource.BETTER_LYRICS, found.resolution.source)
        }

    @Test
    fun distinguishesDefinitiveNotFoundFromTransientNetworkFailure() =
        runBlocking {
            val notFoundResolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { _, _ -> ProviderFetchOutcome.DefinitiveNotFound },
                    providerTimeoutMs = 200L,
                    hedgeDelayMs = 50L,
                )
            val offlineResolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        if (source == LyricsSource.SIMPMUSIC) {
                            ProviderFetchOutcome.TransientFailure("No internet")
                        } else {
                            ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 200L,
                    hedgeDelayMs = 50L,
                )

            val e1 = withTimeout(1_000L) { notFoundResolver.resolve(request()).toList() }.single() as LyricsResolutionEvent.Exhausted
            val e2 = withTimeout(1_000L) { offlineResolver.resolve(request()).toList() }.single() as LyricsResolutionEvent.Exhausted
            assertTrue(e1.definitiveNotFound)
            assertFalse(e2.definitiveNotFound)
        }

    @Test
    fun confirmedInstrumentalCancelsProvidersAndEmitsConfirmedInstrumental() =
        runBlocking {
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        when (source) {
                            LyricsSource.LRCLIB -> {
                                delay(10L)
                                ProviderFetchOutcome.ConfirmedInstrumental
                            }
                            LyricsSource.SPOTIFY -> {
                                delay(200L)
                                ProviderFetchOutcome.Success(lineSynced("Wrong artist lyrics"))
                            }
                            else -> ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 20L,
                )

            val events = withTimeout(2_000L) { resolver.resolve(request(allowSpotify = true)).toList() }
            val exhausted = events.single() as LyricsResolutionEvent.Exhausted
            assertTrue(exhausted.definitiveNotFound)
            assertTrue(exhausted.confirmedInstrumental)
        }

    @Test
    fun instrumentalTitleSkipsNetworkUnlessUserProtected() =
        runBlocking {
            var queries = 0
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { _, _ ->
                        queries++
                        ProviderFetchOutcome.Success(lineSynced("Should not be fetched"))
                    },
                )

            val req = request().copy(title = "Bloom (Instrumental)")
            val events = withTimeout(1_000L) { resolver.resolve(req).toList() }
            assertEquals(0, queries)
            val exhausted = events.single() as LyricsResolutionEvent.Exhausted
            assertTrue(exhausted.confirmedInstrumental)
        }

    @Test
    fun fallsBackToLetrasStaticLyricsOnlyWhenSyncedProvidersFindNothing() =
        runBlocking {
            val queried = mutableListOf<LyricsSource>()
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        queried.add(source)
                        if (source == LyricsSource.LETRAS) {
                            ProviderFetchOutcome.Success(unsynced("Static Letras verse"))
                        } else {
                            ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 20L,
                )

            val events = withTimeout(2_000L) { resolver.resolve(request()).toList() }
            val found = events.single() as LyricsResolutionEvent.Found
            assertEquals(LyricsSource.LETRAS, found.resolution.source)
            assertEquals("UNSYNCED", found.resolution.lyrics.syncType)
            assertTrue(LyricsSource.LETRAS in queried)
        }

    @Test
    fun neverQueriesLetrasWhenConfirmedInstrumental() =
        runBlocking {
            val queried = mutableListOf<LyricsSource>()
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        queried.add(source)
                        if (source == LyricsSource.LRCLIB) {
                            ProviderFetchOutcome.ConfirmedInstrumental
                        } else {
                            ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 20L,
                )

            val events = withTimeout(2_000L) { resolver.resolve(request()).toList() }
            val exhausted = events.single() as LyricsResolutionEvent.Exhausted
            assertTrue(exhausted.confirmedInstrumental)
            assertFalse(LyricsSource.LETRAS in queried)
        }

    @Test
    fun upgradesOverflowingCachedSyncedLyricsWithDurationFittingResult() =
        runBlocking {
            val overflowingCache =
                Lyrics(
                    error = false,
                    syncType = "LINE_SYNCED",
                    lines =
                        listOf(
                            Line(startTimeMs = "18770", endTimeMs = "20830", syllables = null, words = "Eles se perguntam quando que eu vou parar"),
                            Line(startTimeMs = "142160", endTimeMs = "145820", syllables = null, words = "I searched to find a love within"),
                        ),
                )
            val cleanSynced =
                Lyrics(
                    error = false,
                    syncType = "LINE_SYNCED",
                    lines =
                        listOf(
                            Line(startTimeMs = "10380", endTimeMs = "13090", syllables = null, words = "Eles se perguntam quando que eu vou parar"),
                            Line(startTimeMs = "136650", endTimeMs = "139650", syllables = null, words = "I searched to find a love within"),
                        ),
                )
            val resolver =
                LyricsResolver(
                    readCache = { overflowingCache },
                    fetchSource = { source, _ ->
                        if (source == LyricsSource.LRCLIB) {
                            ProviderFetchOutcome.Success(cleanSynced)
                        } else {
                            ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 20L,
                )

            val events =
                withTimeout(2_000L) {
                    resolver
                        .resolve(
                            request(allowUpgradeScan = false).copy(durationSeconds = 141),
                        ).toList()
                }
            assertEquals(2, events.size)
            val second = events[1] as LyricsResolutionEvent.Found
            assertEquals(LyricsSource.LRCLIB, second.resolution.source)
            assertEquals("10380", second.resolution.lyrics.lines?.first()?.startTimeMs)
        }

    @Test
    fun blocksFastWrongBetterLyricsWhenVerifiedLrclibDisagrees() =
        runBlocking {
            val lrclibOnde =
                Lyrics(
                    error = false,
                    syncType = "LINE_SYNCED",
                    lines =
                        listOf(
                            Line(startTimeMs = "17600", endTimeMs = "22790", syllables = null, words = "E por falar em saudade, onde anda você?"),
                            Line(startTimeMs = "22790", endTimeMs = "27230", syllables = null, words = "Onde andam os seus olhos que a gente não vê?"),
                            Line(startTimeMs = "27230", endTimeMs = "32000", syllables = null, words = "Onde anda esse corpo que me deixou morto de tanto prazer?"),
                        ),
                )
            val wrongBetterLamento =
                Lyrics(
                    error = false,
                    syncType = "RICH_SYNCED",
                    lines =
                        listOf(
                            Line(startTimeMs = "5000", endTimeMs = "8000", syllables = null, words = "<00:05.00>Não <00:05.50>posso <00:06.00>esquecer <00:07.00>ninguém"),
                            Line(startTimeMs = "8000", endTimeMs = "11000", syllables = null, words = "<00:08.00>O <00:08.40>teu <00:09.00>olhar <00:09.80>longe <00:10.40>dos <00:10.80>olhos <00:11.00>meus"),
                            Line(startTimeMs = "11000", endTimeMs = "16000", syllables = null, words = "<00:11.50>Ai <00:12.00>meu <00:13.00>viver <00:14.00>triste <00:15.00>solidão"),
                        ),
                )

            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        when (source) {
                            LyricsSource.BETTER_LYRICS -> {
                                delay(5L)
                                ProviderFetchOutcome.Success(wrongBetterLamento)
                            }
                            LyricsSource.LRCLIB -> {
                                delay(40L)
                                ProviderFetchOutcome.Success(lrclibOnde)
                            }
                            else -> ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 10L,
                )

            val events =
                withTimeout(2_000L) {
                    resolver
                        .resolve(
                            request().copy(
                                title = "Onde Anda Você",
                                artist = "Toquinho, Vinícius de Moraes",
                                durationSeconds = 167,
                            ),
                        ).toList()
                }.filterIsInstance<LyricsResolutionEvent.Found>()

            val finalFound = events.single()
            assertEquals(LyricsSource.LRCLIB, finalFound.resolution.source)
            assertEquals("LINE_SYNCED", finalFound.resolution.lyrics.syncType)
        }

    @Test
    fun promotesFastBetterLyricsWhenVerifiedLrclibConfirmsSameSong() =
        runBlocking {
            val lrclibOnde =
                Lyrics(
                    error = false,
                    syncType = "LINE_SYNCED",
                    lines =
                        listOf(
                            Line(startTimeMs = "17600", endTimeMs = "22790", syllables = null, words = "E por falar em saudade, onde anda você?"),
                            Line(startTimeMs = "22790", endTimeMs = "27230", syllables = null, words = "Onde andam os seus olhos que a gente não vê?"),
                            Line(startTimeMs = "27230", endTimeMs = "32000", syllables = null, words = "Onde anda esse corpo que me deixou morto"),
                        ),
                )
            val matchingBetterRich =
                Lyrics(
                    error = false,
                    syncType = "RICH_SYNCED",
                    lines =
                        listOf(
                            Line(startTimeMs = "17600", endTimeMs = "22790", syllables = null, words = "<00:17.60>E <00:18.00>por <00:18.50>falar <00:19.00>em <00:19.60>saudade, <00:20.80>onde <00:21.50>anda <00:22.00>você?"),
                            Line(startTimeMs = "22790", endTimeMs = "27230", syllables = null, words = "<00:22.79>Onde <00:23.30>andam <00:23.90>os <00:24.20>seus <00:24.80>olhos <00:25.40>que <00:25.70>a <00:26.00>gente <00:26.60>não <00:27.00>vê?"),
                            Line(startTimeMs = "27230", endTimeMs = "32000", syllables = null, words = "<00:27.23>Onde <00:27.80>anda <00:28.40>esse <00:29.00>corpo"),
                        ),
                )

            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        when (source) {
                            LyricsSource.BETTER_LYRICS -> {
                                delay(5L)
                                ProviderFetchOutcome.Success(matchingBetterRich)
                            }
                            LyricsSource.LRCLIB -> {
                                delay(40L)
                                ProviderFetchOutcome.Success(lrclibOnde)
                            }
                            else -> ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 10L,
                )

            val events =
                withTimeout(2_000L) {
                    resolver
                        .resolve(
                            request().copy(
                                title = "Onde Anda Você",
                                artist = "Toquinho, Vinícius de Moraes",
                                durationSeconds = 167,
                            ),
                        ).toList()
                }.filterIsInstance<LyricsResolutionEvent.Found>()

            assertEquals(LyricsSource.BETTER_LYRICS, events.last().resolution.source)
            assertEquals("RICH_SYNCED", events.last().resolution.lyrics.syncType)
        }

    @Test
    fun discardsContaminatedCacheWhenHeaderContradictsTrack() =
        runBlocking {
            val contaminatedCache =
                Lyrics(
                    error = false,
                    syncType = "RICH_SYNCED",
                    lines =
                        listOf(
                            Line(startTimeMs = "0", endTimeMs = "3000", syllables = null, words = "<00:00.50>Lamento - Antonio Carlos Jobim（安东尼奥·卡洛斯·乔宾）"),
                            Line(startTimeMs = "3000", endTimeMs = "6000", syllables = null, words = "<00:03.50>Não posso esquecer"),
                        ),
                )
            val lrclibClean = lineSynced("E por falar em saudade, onde anda você?")
            val resolver =
                LyricsResolver(
                    readCache = { contaminatedCache },
                    fetchSource = { source, _ ->
                        if (source == LyricsSource.LRCLIB) {
                            ProviderFetchOutcome.Success(lrclibClean)
                        } else {
                            ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 10L,
                )

            val events =
                withTimeout(2_000L) {
                    resolver
                        .resolve(
                            request(allowUpgradeScan = false).copy(
                                title = "Onde Anda Você",
                                artist = "Toquinho, Vinícius de Moraes",
                                durationSeconds = 167,
                            ),
                        ).toList()
                }.filterIsInstance<LyricsResolutionEvent.Found>()

            val found = events.single()
            assertEquals(LyricsSource.LRCLIB, found.resolution.source)
            assertFalse(found.resolution.fromCache)
        }

    @Test
    fun rejectsWrongBetterLyricsWhenLrclibIsNotFoundAndLetrasJudgeDisagrees() =
        runBlocking {
            val wrongBetter =
                Lyrics(
                    error = false,
                    syncType = "RICH_SYNCED",
                    lines =
                        listOf(
                            Line("0", "4000", words = "<00:01.00>Totally <00:01.50>unrelated <00:02.00>chorus <00:02.50>about <00:03.00>midnight"),
                            Line("4000", "8000", words = "<00:04.00>Dancing <00:04.50>through <00:05.00>tokyo <00:05.50>neon <00:06.00>streets"),
                        ),
                )
            val verifiedLetras =
                Lyrics(
                    error = false,
                    syncType = "UNSYNCED",
                    lines =
                        listOf(
                            Line("0", "0", words = "E por falar em saudade onde anda você"),
                            Line("0", "0", words = "Onde andam os seus olhos que a gente não vê"),
                            Line("0", "0", words = "Onde anda esse corpo que me deixou morto"),
                        ),
                )

            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        when (source) {
                            LyricsSource.BETTER_LYRICS -> ProviderFetchOutcome.Success(wrongBetter)
                            LyricsSource.LETRAS -> ProviderFetchOutcome.Success(verifiedLetras)
                            else -> ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 10L,
                )

            val events =
                withTimeout(2_000L) {
                    resolver
                        .resolve(
                            request().copy(
                                title = "Onde Anda Você",
                                artist = "Toquinho, Vinícius de Moraes",
                                durationSeconds = 167,
                            ),
                        ).toList()
                }.filterIsInstance<LyricsResolutionEvent.Found>()

            val found = events.single()
            assertEquals(LyricsSource.LETRAS, found.resolution.source)
            assertEquals("E por falar em saudade onde anda você", found.resolution.lyrics.lines?.first()?.words)
        }

    @Test
    fun acceptsBetterLyricsWhenLrclibMissingAndLetrasConfirmsOrAlsoMissing() =
        runBlocking {
            val matchingBetter =
                Lyrics(
                    error = false,
                    syncType = "RICH_SYNCED",
                    lines =
                        listOf(
                            Line("1000", "4000", words = "<00:01.00>She <00:01.50>gets <00:02.00>lonely <00:02.50>and <00:03.00>wants <00:03.50>to <00:03.80>hold <00:04.00>me"),
                            Line("4000", "8000", words = "<00:04.50>Call <00:05.00>my <00:05.50>name <00:06.00>when <00:06.50>you <00:07.00>miss <00:07.50>me"),
                        ),
                )
            val resolverLetras404 =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        if (source == LyricsSource.BETTER_LYRICS) {
                            ProviderFetchOutcome.Success(matchingBetter)
                        } else {
                            ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 10L,
                )

            val events =
                withTimeout(2_000L) {
                    resolverLetras404.resolve(request()).toList()
                }.filterIsInstance<LyricsResolutionEvent.Found>()
            assertEquals(LyricsSource.BETTER_LYRICS, events.single().resolution.source)
        }

    @Test
    fun verifiedLrclibReplacesWrongSimpMusicSubmissionAtSameQualityTier() =
        runBlocking {
            val wrongSimpMusic =
                Lyrics(
                    error = false,
                    syncType = "LINE_SYNCED",
                    lines =
                        listOf(
                            Line("1000", "4000", words = "Completamente outra letra de amor antigo"),
                            Line("4000", "8000", words = "Versos trocados que não pertencem a essa música"),
                        ),
                )
            val rightLrclib =
                Lyrics(
                    error = false,
                    syncType = "LINE_SYNCED",
                    lines =
                        listOf(
                            Line("1500", "5000", words = "E por falar em saudade onde anda você"),
                            Line("5000", "9000", words = "Onde andam os seus olhos que a gente não vê"),
                        ),
                )
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        when (source) {
                            LyricsSource.SIMPMUSIC -> ProviderFetchOutcome.Success(wrongSimpMusic)
                            LyricsSource.LRCLIB -> {
                                delay(25L)
                                ProviderFetchOutcome.Success(rightLrclib)
                            }
                            else -> ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 10L,
                )

            val events =
                withTimeout(2_000L) {
                    resolver.resolve(request()).toList()
                }.filterIsInstance<LyricsResolutionEvent.Found>()

            assertEquals(listOf(LyricsSource.SIMPMUSIC, LyricsSource.LRCLIB), events.map { it.resolution.source })
            assertEquals("E por falar em saudade onde anda você", events.last().resolution.lyrics.lines?.first()?.words)
        }

    @Test
    fun ytmOfficialJudgeBlocksWrongUnverifiedSimpMusicAndServesCleanStaticLyrics() =
        runBlocking {
            val wrongSimpMusic =
                Lyrics(
                    error = false,
                    syncType = "LINE_SYNCED",
                    lines =
                        listOf(
                            Line("1000", "5000", words = "Totally unrelated lyrics from another artist"),
                            Line("5000", "10000", words = "Wrong song lines uploaded on community db"),
                        ),
                )
            val officialYtm =
                Lyrics(
                    error = false,
                    syncType = "UNSYNCED",
                    lines =
                        listOf(
                            Line("0", "0", words = "Valei-me Deus é o fim do nosso amor"),
                            Line("0", "0", words = "Perdoa por favor eu sei que o erro aconteceu"),
                            Line("0", "0", words = "Mas não sei o que fez tudo mudar de vez"),
                        ),
                )
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        when (source) {
                            LyricsSource.SIMPMUSIC ->
                                ProviderFetchOutcome.Success(wrongSimpMusic, requiresVerification = true)
                            LyricsSource.YTM_OFFICIAL -> {
                                delay(25L)
                                ProviderFetchOutcome.Success(officialYtm)
                            }
                            else -> ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 10L,
                )

            val events =
                withTimeout(2_000L) {
                    resolver
                        .resolve(
                            request(preferred = LyricsSource.BETTER_LYRICS).copy(
                                title = "Flor De Lis (Ao Vivo)",
                                artist = "Emílio Santiago, Alcione",
                                durationSeconds = 169,
                            ),
                        ).toList()
                }.filterIsInstance<LyricsResolutionEvent.Found>()

            val found = events.single()
            assertEquals(LyricsSource.YTM_OFFICIAL, found.resolution.source)
            assertEquals("UNSYNCED", found.resolution.lyrics.syncType)
        }

    @Test
    fun revalidateStaleCacheReplacesPreUpgradeOutOfSyncCacheWithYtmOfficialStatic() =
        runBlocking {
            val staleCachedStudioLrc =
                Lyrics(
                    error = false,
                    syncType = "LINE_SYNCED",
                    lines =
                        listOf(
                            Line("1000", "5000", words = "Stale studio synced line one"),
                            Line("5000", "9000", words = "Stale studio synced line two"),
                        ),
                )
            val cleanYtmOfficial =
                Lyrics(
                    error = false,
                    syncType = "UNSYNCED",
                    lines =
                        listOf(
                            Line("0", "0", words = "Valei-me Deus é o fim do nosso amor"),
                            Line("0", "0", words = "Perdoa por favor eu sei que o erro aconteceu"),
                        ),
                )
            val resolver =
                LyricsResolver(
                    readCache = { staleCachedStudioLrc },
                    fetchSource = { source, _ ->
                        when (source) {
                            LyricsSource.YTM_OFFICIAL -> ProviderFetchOutcome.Success(cleanYtmOfficial)
                            else -> ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 10L,
                )

            val events =
                withTimeout(2_000L) {
                    resolver
                        .resolve(
                            request(preferred = LyricsSource.BETTER_LYRICS).copy(
                                title = "Flor De Lis (Ao Vivo)",
                                artist = "Emílio Santiago",
                                durationSeconds = 169,
                                revalidateStaleCache = true,
                            ),
                        ).toList()
                }.filterIsInstance<LyricsResolutionEvent.Found>()

            assertEquals(listOf(LyricsSource.OFFLINE, LyricsSource.YTM_OFFICIAL), events.map { it.resolution.source })
            assertEquals("UNSYNCED", events.last().resolution.lyrics.syncType)
        }

    @Test
    fun earlyFallbackWindowReleasesVerifiedStaticLyricsThenUpgradesWhenSyncedArrives() =
        runBlocking {
            val emittedTimes = mutableListOf<Pair<LyricsSource, String?>>()
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        when (source) {
                            LyricsSource.YTM_OFFICIAL -> ProviderFetchOutcome.Success(unsynced("Static early words"))
                            LyricsSource.LRCLIB -> {
                                delay(160L)
                                ProviderFetchOutcome.Success(lineSynced("Static early words"))
                            }
                            else -> ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 20L,
                    earlyFallbackReleaseMs = 60L,
                )

            withTimeout(2_000L) {
                resolver
                    .resolve(request(preferred = LyricsSource.LRCLIB).copy(preferYtmOfficialFirst = true))
                    .collect { event ->
                        if (event is LyricsResolutionEvent.Found) {
                            emittedTimes += event.resolution.source to event.resolution.lyrics.syncType
                        }
                    }
            }

            assertEquals(
                listOf<Pair<LyricsSource, String?>>(
                    LyricsSource.YTM_OFFICIAL to "UNSYNCED",
                    LyricsSource.LRCLIB to "LINE_SYNCED",
                ),
                emittedTimes,
            )
        }

    @Test
    fun truncatedSyncedCandidateDoesNotStopScanEarlyAndIsReplacedByCompleteSheet() =
        runBlocking {
            val truncatedLrc =
                Lyrics(
                    syncType = "RICH_SYNCED",
                    lines =
                        List(8) { idx ->
                            val start = idx * 5_000L + 1_000L
                            Line("0", start.toString(), words = "<00:01.00>Opening verse line $idx stays")
                        },
                )
            val fullOfficial =
                Lyrics(
                    syncType = "UNSYNCED",
                    lines =
                        List(20) { idx ->
                            when (idx) {
                                18 -> Line("0", "0", words = "Penultimate outro line shining bright")
                                19 -> Line("0", "0", words = "Final closing chorus forever tonight")
                                else -> Line("0", "0", words = "Opening verse line $idx stays")
                            }
                        },
                )
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        when (source) {
                            LyricsSource.LRCLIB -> ProviderFetchOutcome.Success(truncatedLrc)
                            LyricsSource.YTM_OFFICIAL -> {
                                delay(40L)
                                ProviderFetchOutcome.Success(fullOfficial)
                            }
                            else -> ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 20L,
                )

            val events =
                withTimeout(2_000L) {
                    resolver
                        .resolve(request(preferred = LyricsSource.LRCLIB).copy(durationSeconds = 200))
                        .toList()
                }.filterIsInstance<LyricsResolutionEvent.Found>()

            assertEquals(LyricsSource.YTM_OFFICIAL, events.last().resolution.source)
            assertEquals(20, events.last().resolution.lyrics.lines?.size)
        }

    @Test
    fun offlineCacheHitReturnsCachedLyricsWithoutCallingProviders() =
        runBlocking {
            var fetchCalls = 0
            val cached = lineSynced("cached line")
            val resolver =
                LyricsResolver(
                    readCache = { cached },
                    fetchSource = { _, _ ->
                        fetchCalls++
                        ProviderFetchOutcome.Success(richSynced("online"))
                    },
                    isOnline = { false },
                )

            val events =
                withTimeout(1_000L) {
                    resolver
                        .resolve(request(allowUpgradeScan = true))
                        .toList()
                }

            assertEquals(0, fetchCalls)
            assertEquals(1, events.size)
            val found = events.single() as LyricsResolutionEvent.Found
            assertTrue(found.resolution.fromCache)
            assertEquals(LyricsSource.OFFLINE, found.resolution.source)
        }

    @Test
    fun offlineCacheMissExhaustsNonDefinitivelyWithoutCallingProviders() =
        runBlocking {
            var fetchCalls = 0
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { _, _ ->
                        fetchCalls++
                        ProviderFetchOutcome.DefinitiveNotFound
                    },
                    isOnline = { false },
                )

            val events =
                withTimeout(1_000L) {
                    resolver
                        .resolve(request())
                        .toList()
                }

            assertEquals(0, fetchCalls)
            val exhausted = events.single() as LyricsResolutionEvent.Exhausted
            assertFalse(exhausted.definitiveNotFound)
        }

    @Test
    fun cacheHitEmitsImmediatelyAndCancellingDuringDebounceSkipsNetwork() =
        runBlocking {
            var fetchCalls = 0
            val cached = lineSynced("cached instant line")
            val resolver =
                LyricsResolver(
                    readCache = { cached },
                    fetchSource = { _, _ ->
                        fetchCalls++
                        ProviderFetchOutcome.Success(richSynced("online upgrade"))
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 20L,
                )

            val received = mutableListOf<LyricsResolutionEvent>()
            val job =
                launch {
                    resolver
                        .resolve(request(allowUpgradeScan = true).copy(networkFetchDelayMs = 500L))
                        .collect { received.add(it) }
                }

            withTimeout(250L) {
                while (received.isEmpty()) {
                    delay(10L)
                }
            }
            job.cancel()
            job.join()

            assertEquals(1, received.size)
            val found = received.single() as LyricsResolutionEvent.Found
            assertTrue(found.resolution.fromCache)
            assertEquals(0, fetchCalls)
        }

    @Test
    fun cancelingDuringNetworkDebounceNeverQueriesProviders() =
        runBlocking {
            var fetchCalls = 0
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { _, _ ->
                        fetchCalls++
                        ProviderFetchOutcome.DefinitiveNotFound
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 20L,
                )

            val job =
                launch {
                    resolver
                        .resolve(request().copy(networkFetchDelayMs = 500L))
                        .collect {}
                }
            delay(50L)
            job.cancel()
            job.join()

            assertEquals(0, fetchCalls)
        }

    @Test
    fun offlineStaleUnsyncedCacheIsBlockedForDerivedAlteredTrack() =
        runBlocking {
            val resolver =
                LyricsResolver(
                    readCache = { unsynced("I watched you change") },
                    fetchSource = { _, _ -> ProviderFetchOutcome.DefinitiveNotFound },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 20L,
                )

            val req =
                request().copy(
                    allowNetwork = false,
                    title = "Change (B3AKY Remix)",
                    artist = "Deftones",
                )
            val events = withTimeout(1_000L) { resolver.resolve(req).toList() }
            assertFalse(events.any { it is LyricsResolutionEvent.Found })
            val exhausted = events.single() as LyricsResolutionEvent.Exhausted
            assertTrue(exhausted.cacheInvalidated)
        }

    @Test
    fun ytmOfficialLyricsAreRejectedForDerivedRemix() =
        runBlocking {
            val resolver =
                LyricsResolver(
                    readCache = { null },
                    fetchSource = { source, _ ->
                        when (source) {
                            LyricsSource.YTM_OFFICIAL -> ProviderFetchOutcome.Success(lineSynced("Original song lyrics"))
                            LyricsSource.LETRAS -> ProviderFetchOutcome.Success(unsynced("Original plain lyrics"))
                            else -> ProviderFetchOutcome.DefinitiveNotFound
                        }
                    },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 20L,
                )

            val req =
                request().copy(
                    title = "Change (B3AKY Remix)",
                    artist = "Deftones",
                )
            val events = withTimeout(2_000L) { resolver.resolve(req).toList() }
            assertFalse(events.any { it is LyricsResolutionEvent.Found })
            assertTrue(events.single() is LyricsResolutionEvent.Exhausted)
        }

    @Test
    fun cachedLdnWithLine0TitleHeaderEmitsSanitizedAndFlagsCacheSanitized() =
        runBlocking {
            val cachedLdn =
                Lyrics(
                    error = false,
                    syncType = "LINE_SYNCED",
                    lines =
                        listOf(
                            com.maxrave.domain.data.model.metadata.Line(
                                startTimeMs = "6000",
                                endTimeMs = "7000",
                                syllables = null,
                                words = "LDN",
                            ),
                            com.maxrave.domain.data.model.metadata.Line(
                                startTimeMs = "8000",
                                endTimeMs = "11000",
                                syllables = null,
                                words = "Riding through the city on my bike all day",
                            ),
                            com.maxrave.domain.data.model.metadata.Line(
                                startTimeMs = "12000",
                                endTimeMs = "15000",
                                syllables = null,
                                words = "Cause the filth took away my license",
                            ),
                        ),
                )
            val resolver =
                LyricsResolver(
                    readCache = { cachedLdn },
                    fetchSource = { _, _ -> ProviderFetchOutcome.DefinitiveNotFound },
                    providerTimeoutMs = 500L,
                    hedgeDelayMs = 20L,
                )

            val req =
                request().copy(
                    allowNetwork = false,
                    title = "LDN",
                    artist = "Lily Allen",
                )
            val events = withTimeout(1_000L) { resolver.resolve(req).toList() }
            val found = events.single() as LyricsResolutionEvent.Found
            assertTrue(found.resolution.fromCache)
            assertTrue(found.resolution.cacheSanitized)
            assertEquals(
                listOf(
                    "Riding through the city on my bike all day",
                    "Cause the filth took away my license",
                ),
                found.resolution.lyrics.lines?.map { it.words },
            )
        }
}
