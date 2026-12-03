package com.maxrave.domain.lyrics

import com.maxrave.domain.data.model.metadata.Lyrics
import kotlin.math.abs

object LyricsTranslationSyncValidator {
    private const val MIN_COVERAGE_RATIO = 0.85f

    fun isOutOfSync(
        originalLyrics: Lyrics,
        translatedLyrics: Lyrics,
    ): Boolean {
        val originalLines = originalLyrics.lines ?: return false
        val translatedLines = translatedLyrics.lines ?: return false
        if (originalLines.isEmpty() || translatedLines.isEmpty()) return false

        val translatableOriginal =
            originalLines.filter { line ->
                val clean = LyricsHeaderSanitizer.stripRichSyncTags(line.words)
                clean.any { it.isLetterOrDigit() }
            }
        val nonBlankTranslated = translatedLines.filter { it.words.isNotBlank() }
        if (translatableOriginal.isEmpty()) return false
        if (nonBlankTranslated.isEmpty()) return true

        // Reject translations that merged multiple verses into fewer timestamps (leaving blank gaps).
        if (nonBlankTranslated.size.toFloat() / translatableOriginal.size.toFloat() < MIN_COVERAGE_RATIO) {
            return true
        }

        val usedIndices = mutableSetOf<Int>()
        var matchedCount = 0
        translatableOriginal.forEach { originalLine ->
            val originalTime = originalLine.startTimeMs.toLongOrNull() ?: 0L
            var bestIndex = -1
            var bestDiff = Long.MAX_VALUE
            nonBlankTranslated.forEachIndexed { index, line ->
                if (index !in usedIndices) {
                    val diff = abs((line.startTimeMs.toLongOrNull() ?: 0L) - originalTime)
                    if (diff < bestDiff) {
                        bestDiff = diff
                        bestIndex = index
                    }
                }
            }
            if (bestIndex >= 0 && bestDiff <= 1000L) {
                usedIndices.add(bestIndex)
                matchedCount++
            }
        }

        val coverage = matchedCount.toFloat() / translatableOriginal.size.toFloat()
        return coverage < MIN_COVERAGE_RATIO
    }

    /**
     * Returns `true` when [translatedLyrics] is an untranslated copy of [originalLyrics]
     * (e.g. an English song echoed back verbatim for a `pt-BR` target). Short 1-2 word lines
     * ("Yeah", "Baby") are ignored, and if [LyricsLanguageDetector] confirms the output itself
     * is already written in [targetLanguage] it is not flagged as an echo.
     */
    fun isUntranslatedEcho(
        originalLyrics: Lyrics,
        translatedLyrics: Lyrics,
        targetLanguage: String? = null,
    ): Boolean {
        val originalLines = originalLyrics.lines ?: return false
        val translatedLines = translatedLyrics.lines ?: return false
        if (originalLines.isEmpty() || translatedLines.isEmpty()) return false

        val targetBase = LyricsLanguageDetector.normalizeBaseLanguage(targetLanguage)
        if (targetBase.isNotEmpty() && LyricsLanguageDetector.detectBaseLanguage(translatedLyrics) == targetBase) {
            return false
        }

        val isSynced =
            originalLyrics.syncType != "UNSYNCED" && translatedLyrics.syncType != "UNSYNCED"
        var substantive = 0
        var echoed = 0

        originalLines.forEachIndexed { idx, origLine ->
            val cleanOrig = LyricsHeaderSanitizer.stripRichSyncTags(origLine.words).trim()
            val wordCount = cleanOrig.split(' ').count { token -> token.any { it.isLetter() } }
            if (wordCount < 3) return@forEachIndexed

            val candidateText =
                if (!isSynced) {
                    translatedLines.getOrNull(idx)?.words.orEmpty()
                } else {
                    val origTime = origLine.startTimeMs.toLongOrNull()
                    if (origTime != null && translatedLines.size != originalLines.size) {
                        translatedLines
                            .minByOrNull { abs((it.startTimeMs.toLongOrNull() ?: 0L) - origTime) }
                            ?.takeIf { abs((it.startTimeMs.toLongOrNull() ?: 0L) - origTime) <= 1000L }
                            ?.words
                            .orEmpty()
                    } else {
                        translatedLines.getOrNull(idx)?.words.orEmpty()
                    }
                }

            val normOrig = normalizeAlphanumeric(cleanOrig)
            val normTrans = normalizeAlphanumeric(LyricsHeaderSanitizer.stripRichSyncTags(candidateText))
            if (normOrig.isNotEmpty()) {
                substantive++
                if (normOrig == normTrans) echoed++
            }
        }

        if (substantive == 0) return false
        return echoed.toFloat() / substantive.toFloat() >= 0.45f
    }

    private fun normalizeAlphanumeric(text: String): String =
        buildString(text.length) {
            for (ch in text.lowercase()) {
                if (ch.isLetterOrDigit()) append(ch)
            }
        }
}
