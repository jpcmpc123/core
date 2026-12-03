package org.simpmusic.lyrics.parser

import com.maxrave.domain.data.model.metadata.Line
import com.maxrave.domain.data.model.metadata.Lyrics
import kotlin.math.abs

private const val NATIVE_ALIGN_TOLERANCE_MS = 300L
private const val NATIVE_MIN_COVERAGE = 0.85f
private const val NATIVE_MAX_ECHO_RATIO = 0.45f
private val NATIVE_RICH_TAG_REGEX = Regex("""<\d{1,3}:\d{2}(?:[.:]\d{1,3})?>""")

/**
 * Aligns a native provider translation (e.g. Apple Music TTML `xml:lang="pt-BR"` block extracted by
 * [extractTtmlEmbeddedTranslation]) onto the final, sanitized [original] lyrics by line start time.
 *
 * Returns `null` (so the caller falls back to Letras/Vagalume/neural translation) when:
 * - fewer than 85% of the translatable original lines received a translation, or
 * - the "translation" mostly repeats the original text (same-language echo).
 */
fun alignNativeTranslationToLyrics(
    original: Lyrics,
    translationByStartMs: Map<Long, String>,
): Lyrics? {
    val originalLines = original.lines.orEmpty()
    if (originalLines.isEmpty() || translationByStartMs.isEmpty()) return null
    if (original.syncType != "LINE_SYNCED" && original.syncType != "RICH_SYNCED") return null

    val candidates = translationByStartMs.entries.sortedBy { it.key }
    val used = HashSet<Long>()
    var translatable = 0
    var matched = 0
    var echoed = 0
    var substantive = 0

    val outLines =
        originalLines.map { line ->
            val plain = NATIVE_RICH_TAG_REGEX.replace(line.words, " ").replace(Regex("\\s+"), " ").trim()
            val start = line.startTimeMs.toLongOrNull()
            val hasLetters = plain.any { it.isLetterOrDigit() }
            if (hasLetters) translatable++
            val best =
                if (start != null && hasLetters) {
                    candidates
                        .asSequence()
                        .filter { it.key !in used && abs(it.key - start) <= NATIVE_ALIGN_TOLERANCE_MS }
                        .minByOrNull { abs(it.key - start) }
                } else {
                    null
                }
            val text =
                if (best != null) {
                    used.add(best.key)
                    matched++
                    if (plain.split(' ').count { it.isNotBlank() } >= 3) {
                        substantive++
                        if (normalizeForEcho(plain) == normalizeForEcho(best.value)) echoed++
                    }
                    best.value
                } else {
                    ""
                }
            Line(
                startTimeMs = line.startTimeMs,
                endTimeMs = line.endTimeMs,
                syllables = null,
                words = text,
            )
        }

    if (translatable == 0) return null
    if (matched.toFloat() / translatable < NATIVE_MIN_COVERAGE) return null
    if (substantive > 0 && echoed.toFloat() / substantive >= NATIVE_MAX_ECHO_RATIO) return null

    return Lyrics(
        error = false,
        lines = outLines,
        syncType = "LINE_SYNCED",
        simpMusicLyrics = null,
    )
}

private fun normalizeForEcho(text: String): String =
    buildString(text.length) {
        for (ch in text.lowercase()) {
            if (ch.isLetterOrDigit()) append(ch)
        }
    }
