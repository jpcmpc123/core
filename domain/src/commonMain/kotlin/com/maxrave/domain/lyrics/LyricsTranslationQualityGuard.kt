package com.maxrave.domain.lyrics

import com.maxrave.domain.data.model.metadata.Lyrics

/**
 * Validates web-scraped / community translations (Letras, Vagalume, SimpMusic DB) before they are
 * shown or cached so archaic early-2000s machine-translated relics with leaked English slang,
 * stray apostrophes, or literal calques are rejected and fall through to DeepL / Microsoft Edge.
 */
object LyricsTranslationQualityGuard {
    // Untranslated English colloquial contractions / slang / function words that never occur in valid Portuguese.
    private val PT_ENGLISH_LEAK_REGEX =
        Regex(
            """(?<![\p{L}\p{N}])(?:smokin['’]?|makin['’]?|tryin['’]?|livin['’]?|dancin['’]?|cryin['’]?|hopin['’]?|doin['’]?|goin['’]?|comin['’]?|nothin['’]?|somethin['’]?|gonna|wanna|gotta|ain['’]t|['’]?cuz|['’]cause|she|they|their|would|could|should|doesn['’]t|didn['’]t|wasn['’]t|weren['’]t|can['’]t|won['’]t|i['’]m|you['’]re|we['’]re|they['’]re)(?![\p{L}\p{N}])""",
            RegexOption.IGNORE_CASE,
        )

    // Broken early-2000s machine-translation artifacts seen in unmoderated lyric sites.
    private val PT_GARBAGE_ARTIFACT_REGEX =
        Regex(
            """(?:,\s*e\s+I\s*$|['’]porque\b|\bbloqueio para baixo\b|\bpor um pouco a dinheiro\b|\bea\s+(?:única|unica|gente|vida|minha|meu|sua|seu)\b|\b(?:relacionar|passar|ver)\s+ta\b)""",
            RegexOption.IGNORE_CASE,
        )

    // Portuguese does not end conjugated words with trailing apostrophes ("pode'", "smokin'").
    private val STRAY_APOSTROPHE_AFTER_WORD_REGEX =
        Regex("""\b\p{L}{2,}['’](?=\s|$|[,.!?])""")

    /**
     * Returns `true` if [translatedLyrics] exhibits clear signs of corrupted or archaic
     * machine-translated output for [targetLanguage] (currently specialized for Portuguese targets).
     */
    fun isLowQualityTranslation(
        originalLyrics: Lyrics,
        translatedLyrics: Lyrics,
        targetLanguage: String,
    ): Boolean {
        val targetBase = LyricsLanguageDetector.normalizeBaseLanguage(targetLanguage)
        if (targetBase != "pt") return false

        val origLines = originalLyrics.lines.orEmpty()
        val transLines = translatedLyrics.lines.orEmpty()
        if (transLines.isEmpty()) return true

        var nonBlank = 0
        var flaggedLines = 0
        var lowercaseStartLines = 0
        var multiWordLines = 0

        transLines.forEachIndexed { idx, line ->
            val words = line.words.trim()
            if (words.isEmpty()) return@forEachIndexed
            nonBlank++

            val origWords = origLines.getOrNull(idx)?.words.orEmpty()
            val wordTokens = words.split(' ').filter { token -> token.any { it.isLetterOrDigit() } }
            if (wordTokens.size >= 4) {
                multiWordLines++
                val firstLetter = words.firstOrNull { it.isLetter() }
                if (firstLetter != null && firstLetter.isLowerCase()) {
                    val prevText = transLines.getOrNull(idx - 1)?.words?.trim().orEmpty()
                    val prevEndedCleanly = prevText.isEmpty() || prevText.last() in setOf('.', '?', '!', '…')
                    if (prevEndedCleanly) lowercaseStartLines++
                }
            }

            var lineFlagged = false
            if (PT_GARBAGE_ARTIFACT_REGEX.containsMatchIn(words)) {
                lineFlagged = true
            } else if (PT_ENGLISH_LEAK_REGEX.containsMatchIn(words)) {
                val sameLine = words.equals(origWords.trim(), ignoreCase = true)
                if (!sameLine || wordTokens.size >= 3) {
                    lineFlagged = true
                }
            } else if (STRAY_APOSTROPHE_AFTER_WORD_REGEX.containsMatchIn(words)) {
                lineFlagged = true
            }

            if (lineFlagged) flaggedLines++
        }

        if (nonBlank == 0) return true

        val leakThreshold = if (nonBlank <= 6) 1 else 2
        if (flaggedLines >= leakThreshold) return true

        if (flaggedLines >= 1 && multiWordLines >= 6 && lowercaseStartLines.toFloat() / multiWordLines >= 0.45f) {
            return true
        }

        return false
    }
}
