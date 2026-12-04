package com.maxrave.domain.lyrics

import com.maxrave.domain.data.model.metadata.Line
import com.maxrave.domain.data.model.metadata.Lyrics
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LyricsTranslationQualityGuardTest {
    private fun syncedLyrics(lines: List<String>): Lyrics =
        Lyrics(
            error = false,
            syncType = "LINE_SYNCED",
            lines =
                lines.mapIndexed { idx, text ->
                    val t = (idx + 1) * 3000L
                    Line(
                        endTimeMs = (t + 2500L).toString(),
                        startTimeMs = t.toString(),
                        syllables = emptyList(),
                        words = text,
                    )
                },
        )

    @Test
    fun rejectsBrokenVagalumeMachineTranslationForWhatWouldYouDo() {
        val original =
            syncedLyrics(
                listOf(
                    "Boys and girls wanna hear a true story?",
                    "Saturday night I was at this real wild party",
                    "They had the liquor overflowing the cup",
                    "About 5 or 6 strippers trying to work for a buck",
                    "And I took one girl outside with me",
                    "And the only way to feed him is to, sleep with a man for a little bit of money",
                    "Somewhere smoking rock now, in and out of lockdown",
                    "Get up on my feet and stop makin' tired excuses",
                ),
            )
        val vagalumeGarbage =
            syncedLyrics(
                listOf(
                    "Meninos e meninas quero ouvir uma história verdadeira?",
                    "noite de sábado foi em uma festa selvagem real",
                    "Eles tinham o licor transbordar o copo",
                    "Cerca de cinco seis strippers ta tentando trabalhar por um dólar, e I",
                    "Teve uma menina fora comigo",
                    "ea única maneira de alimentá-lo é, dormir com um homem por um pouco a dinheiro",
                    "algum lugar smokin 'rock agora dentro e fora do bloqueio para baixo",
                    "Levante-se aos meus pés e parar de desculpas esfarrapadas makin",
                ),
            )

        assertTrue(LyricsTranslationQualityGuard.isLowQualityTranslation(original, vagalumeGarbage, "pt-BR"))
    }

    @Test
    fun acceptsRealLetrasHumanTranslationForWhatWouldYouDoAndContinuationLines() {
        val original =
            syncedLyrics(
                listOf(
                    "Boys and girls wanna hear a true story?",
                    "Saturday night I was at this real wild party",
                    "They had the liquor overflowing the cup",
                    "About 5 or 6 strippers trying to work for a buck",
                    "And I took one girl outside with me",
                    "And the only way to feed him is to, sleep with a man for a little bit of money",
                    "Somewhere smoking rock now, in and out of lockdown",
                    "Then she looked me right square in the eye",
                    "And said, everyday I wake up, hoping to die",
                ),
            )
        val letrasHuman =
            syncedLyrics(
                listOf(
                    "Meninos e meninas, querem ouvir uma história real?",
                    "Sábado à noite eu estava em uma festa realmente louca,",
                    "Tinha bebida transbordando do copo",
                    "Umas cinco ou seis strippers trabalhando em troca de um dólar",
                    "Levei uma delas lá pra fora comigo",
                    "E a única maneira de alimentá-lo é dormindo com um cara em troca de um pouco de grana",
                    "Em algum lugar fumando uma pedra agora, trancado por dentro e por fora",
                    "Então ela me olhou sério nos olhos",
                    "e disse: \"Todos os dias eu acordo querendo morrer\"",
                ),
            )

        assertFalse(LyricsTranslationQualityGuard.isLowQualityTranslation(original, letrasHuman, "pt-BR"))
        assertFalse(LyricsTranslationQualityGuard.isLowQualityTranslation(original, letrasHuman, "es"))
    }
}
