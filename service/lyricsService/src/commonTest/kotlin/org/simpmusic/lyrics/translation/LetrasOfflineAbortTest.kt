package org.simpmusic.lyrics.translation

import com.maxrave.domain.data.model.metadata.Line
import com.maxrave.domain.data.model.metadata.Lyrics
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LetrasOfflineAbortTest {
    private val sampleLyrics =
        Lyrics(
            lines = listOf(Line("0", "1000", words = "Hello world")),
            syncType = "LINE_SYNCED",
        )

    @Test
    fun fetchTranslationAbortsImmediatelyOnOfflineError() =
        runBlocking {
            var calls = 0
            val fetcher = LetrasTranslationFetcher()
            val result =
                fetcher.fetchTranslation(
                    transport =
                        LetrasTransport {
                            calls++
                            LetrasPageFetchResult.OfflineError
                        },
                    songTitle = "Hello World (Official Video)",
                    artistName = "Artist One & Artist Two",
                    originalLyrics = sampleLyrics,
                    targetLanguage = "pt-BR",
                )

            assertNull(result)
            assertEquals(1, calls)
        }

    @Test
    fun fetchOriginalLyricsAbortsImmediatelyOnOfflineError() =
        runBlocking {
            var calls = 0
            val fetcher = LetrasTranslationFetcher()
            val result =
                fetcher.fetchOriginalLyrics(
                    transport =
                        LetrasTransport {
                            calls++
                            LetrasPageFetchResult.OfflineError
                        },
                    songTitle = "Hello World (Official Video)",
                    artistName = "Artist One & Artist Two",
                )

            assertNull(result)
            assertEquals(1, calls)
        }
}
