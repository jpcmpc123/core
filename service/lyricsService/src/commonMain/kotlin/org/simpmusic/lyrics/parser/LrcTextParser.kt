package org.simpmusic.lyrics.parser

import com.maxrave.domain.extension.decodeHtmlEntities
import com.maxrave.logger.Logger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import org.simpmusic.lyrics.domain.Lyrics
import org.simpmusic.lyrics.models.response.PaxsenixLyricsResponse
import org.simpmusic.lyrics.models.response.PaxsenixSyllable

private const val TAG = "LrcTextParser"

private val LRC_ID_TAG_REGEX = Regex("""\[([A-Za-z#][^:\]]*):(.*)\]""")
private val LRC_LINE_TIME_LIKE_REGEX = Regex("""\[\d+:\d[\d:.]*\]""")
private val LRC_LINE_TIME_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]""")
private val RICH_SYNC_LINE_REGEX = Regex("""^\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\](.+)$""")
private val RICH_SYNC_WORD_TAG_REGEX = Regex("""<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>""")
private val VOICE_MARKER_REGEX = Regex("""^\s*(?:v\d+|bg)\s*:\s*""", RegexOption.IGNORE_CASE)
private val INLINE_HTML_TAG_REGEX = Regex("""</?(?:i|b|u|em|strong|span|br|font|ruby|rt|rp)(?:\s+[^>]*)?>""", RegexOption.IGNORE_CASE)
private val INLINE_TIME_TAG_REGEX = Regex("""<\d{1,3}:\d{2}(?:[.:]\d{1,3})?>|\[\d{1,3}:\d{2}(?:[.:]\d{1,3})?\]""")
private val MULTI_SPACE_REGEX = Regex("""\s+""")

private fun isCjkIdeographOrKana(ch: Char): Boolean {
    val code = ch.code
    return code in 0x3040..0x30FF || // Hiragana + Katakana
        code in 0x3400..0x4DBF || // CJK Ext A
        code in 0x4E00..0x9FFF || // CJK Unified
        code in 0xAC00..0xD7AF || // Hangul
        code in 0xF900..0xFAFF
}

private fun stripTimeTagsSmart(text: String): String {
    if (!INLINE_TIME_TAG_REGEX.containsMatchIn(text)) return text
    val sb = StringBuilder(text.length)
    var lastEnd = 0
    for (m in INLINE_TIME_TAG_REGEX.findAll(text)) {
        sb.append(text, lastEnd, m.range.first)
        val prev = sb.lastOrNull()
        val next = text.getOrNull(m.range.last + 1)
        val needsSpace =
            prev != null &&
                next != null &&
                !prev.isWhitespace() &&
                !next.isWhitespace() &&
                prev !in "-–—/([\"'“‘" &&
                next !in ",.!?;:)]}\"'”’-–—" &&
                !isCjkIdeographOrKana(prev) &&
                !isCjkIdeographOrKana(next)
        if (needsSpace) sb.append(' ')
        lastEnd = m.range.last + 1
    }
    sb.append(text, lastEnd, text.length)
    return sb.toString()
}

internal fun cleanInlineLyricText(raw: String): String {
    if ('<' !in raw && '[' !in raw && ':' !in raw) return raw.trim()
    val noTags =
        raw
            .replace(VOICE_MARKER_REGEX, "")
            .replace(INLINE_HTML_TAG_REGEX, "")
    val noTimes = stripTimeTagsSmart(noTags)
    return noTimes
        .replace(VOICE_MARKER_REGEX, "")
        .replace(MULTI_SPACE_REGEX, " ")
        .trim()
}

private fun parseFractionMs(fraction: String): Long =
    when (fraction.length) {
        0 -> 0L
        1 -> (fraction.toLongOrNull() ?: 0L) * 100L
        2 -> (fraction.toLongOrNull() ?: 0L) * 10L
        else -> (fraction.take(3).toLongOrNull() ?: 0L)
    }

private fun MatchResult.parseLrcTimeMs(): Long? {
    val minutes = groupValues[1].toLongOrNull() ?: return null
    val seconds = groupValues[2].toLongOrNull() ?: return null
    if (seconds >= 60L) return null
    return minutes * 60_000L + seconds * 1000L + parseFractionMs(groupValues[3])
}

/**
 * Tolerant line-level LRC parser:
 * - Supports `[m:ss]`, `[mm:ss.x]`, `[mm:ss.xx]`, `[mm:ss.xxx]`, `[mmm:ss.xxx]`, and `[mm:ss:xx]`
 *   with proper sub-second scaling (`1 -> *100`, `2 -> *10`, `3 -> ms`).
 * - Supports multiple timestamps per line, `[offset:+/-ms]`, and empty timed lines (`♫`).
 * - Strips inline rich-sync/LRC/voice/HTML tags so `LINE_SYNCED` output is always clean text.
 * - Ignores metadata ID tags and returns lines sorted ascending by timestamp.
 */
fun parseLrc(data: String): Lyrics {
    if (data.isBlank()) {
        return Lyrics(lyrics = Lyrics.LyricsX(lines = emptyList(), syncType = "LINE_SYNCED"))
    }
    var offsetMs = 0L
    val parsed = ArrayList<Pair<Long, String>>()

    for (rawLine in data.lines()) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) continue

        val tagMatch = LRC_ID_TAG_REGEX.matchEntire(trimmed)
        if (tagMatch != null) {
            val (key, value) = tagMatch.destructured
            if (key.equals("offset", ignoreCase = true)) {
                value.trim().toLongOrNull()?.let { offsetMs = it }
            }
            continue
        }

        val times = ArrayList<Long>(2)
        var badTime = false
        var pos = 0
        while (true) {
            var probe = pos
            while (probe < trimmed.length && trimmed[probe] == ' ' && times.isNotEmpty()) {
                probe++
            }
            val likeMatch = LRC_LINE_TIME_LIKE_REGEX.find(trimmed, probe)?.takeIf { it.range.first == probe } ?: break
            val ms = LRC_LINE_TIME_REGEX.matchEntire(likeMatch.value)?.parseLrcTimeMs()
            if (ms == null) {
                badTime = true
            } else {
                times.add(ms)
            }
            pos = likeMatch.range.last + 1
        }
        if (badTime || times.isEmpty()) continue

        val rest = trimmed.substring(pos)
        val content =
            if (rest.isBlank()) {
                "♫"
            } else {
                cleanInlineLyricText(decodeHtmlEntities(rest.trimStart())).ifEmpty { "♫" }
            }
        times.forEach { rawMs ->
            parsed.add(rawMs to content)
        }
    }

    val linesLyrics =
        parsed
            .map { (rawMs, content) ->
                val shifted = (rawMs - offsetMs).coerceAtLeast(0L)
                shifted to content
            }.sortedBy { it.first }
            .map { (timeInMillis, content) ->
                Lyrics.LyricsX.Line(
                    endTimeMs = "0",
                    startTimeMs = timeInMillis.toString(),
                    syllables = listOf(),
                    words = content,
                )
            }

    return Lyrics(
        lyrics =
            Lyrics.LyricsX(
                lines = linesLyrics,
                syncType = "LINE_SYNCED",
            ),
    )
}

fun parseSyncedLyrics(data: String): Lyrics = parseLrc(data)

fun parseRichSyncLyrics(data: String): Lyrics {
    // Unescape JSON string if needed (remove quotes and replace \n with actual newlines)
    val unescapedData =
        data
            .trim()
            .removePrefix("\"")
            .removeSuffix("\"")
            .replace("\\\\", "\\")
            .replace("\\n", "\n")
            .replace("\\r", "\r")
            .replace("\\t", "\t")

    val lines = unescapedData.lines()
    var offsetMs = 0L
    val lyricsLines = ArrayList<String>(lines.size)

    for (rawLine in lines) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) continue
        val tagMatch = LRC_ID_TAG_REGEX.matchEntire(trimmed)
        if (tagMatch != null) {
            val (key, value) = tagMatch.destructured
            if (key.equals("offset", ignoreCase = true)) {
                value.trim().toLongOrNull()?.let { offsetMs = it }
            }
            continue
        }
        lyricsLines.add(trimmed)
    }

    val parsedEntries = ArrayList<Pair<Long, String>>(lyricsLines.size)
    var hasWordTiming = false
    var failedCount = 0

    lyricsLines.forEach { line ->
        val matchResult = RICH_SYNC_LINE_REGEX.matchEntire(line)
        if (matchResult != null) {
            val rawLineMs = matchResult.parseLrcTimeMs()
            if (rawLineMs == null) {
                failedCount++
                return@forEach
            }
            var content =
                matchResult.groupValues[4]
                    .trimStart()
                    .replace(VOICE_MARKER_REGEX, "")
                    .trimStart()

            if (content.isNotBlank()) {
                val containsWordTags = RICH_SYNC_WORD_TAG_REGEX.containsMatchIn(content)
                if (containsWordTags) {
                    hasWordTiming = true
                    if (offsetMs != 0L) {
                        content =
                            RICH_SYNC_WORD_TAG_REGEX.replace(content) { wordMatch ->
                                val rawWordMs = wordMatch.parseLrcTimeMs() ?: return@replace wordMatch.value
                                val shiftedWordMs = (rawWordMs - offsetMs).coerceAtLeast(0L)
                                "<${formatMsToLrc(shiftedWordMs)}>"
                            }
                    }
                }
                val shiftedLineMs = (rawLineMs - offsetMs).coerceAtLeast(0L)
                parsedEntries.add(shiftedLineMs to content)
            }
        } else {
            failedCount++
        }
    }

    val linesLyrics =
        parsedEntries
            .sortedBy { it.first }
            .map { (timeInMillis, content) ->
                Lyrics.LyricsX.Line(
                    endTimeMs = "0",
                    startTimeMs = timeInMillis.toString(),
                    syllables = listOf(),
                    words = content,
                )
            }

    Logger.d(TAG, "parseRichSyncLyrics parsed=${linesLyrics.size} skipped=$failedCount hasWordTiming=$hasWordTiming")

    return Lyrics(
        lyrics =
            Lyrics.LyricsX(
                lines = linesLyrics,
                syncType = if (hasWordTiming) "RICH_SYNCED" else "LINE_SYNCED",
            ),
    )
}

private val NETEASE_YRC_LINE_REGEX = Regex("""^\[(\d+),(\d+)\](.+)$""")
private val NETEASE_YRC_WORD_REGEX = Regex("""\((\d+),(\d+),(\d+)\)([^(]*)""")

/**
 * Parses NetEase Cloud Music word-level YRC lyrics (`[lineStartMs,lineDurMs](wordStartMs,wordDurMs,0)word`).
 * - Skips metadata JSON header lines (`{"t":...}`).
 * - Preserves word spacing in Latin scripts while keeping individual CJK/Kana syllable timings.
 */
fun parseNetEaseYrcLyrics(data: String): Lyrics {
    if (data.isBlank()) {
        return Lyrics(lyrics = Lyrics.LyricsX(lines = emptyList(), syncType = "LINE_SYNCED"))
    }
    val parsedLines = ArrayList<Lyrics.LyricsX.Line>()
    var wordTimedLineCount = 0
    var multiWordLineCount = 0

    for (rawLine in data.lineSequence()) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("{")) continue
        val lineMatch = NETEASE_YRC_LINE_REGEX.matchEntire(trimmed) ?: continue
        val lineStartMs = lineMatch.groupValues[1].toLongOrNull() ?: continue
        val lineDurMs = lineMatch.groupValues[2].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val body = lineMatch.groupValues[3]

        val wordMatches = NETEASE_YRC_WORD_REGEX.findAll(body).toList()
        if (wordMatches.isEmpty()) {
            val plain = decodeHtmlEntities(body).trim()
            if (plain.isNotEmpty()) {
                parsedLines.add(
                    Lyrics.LyricsX.Line(
                        startTimeMs = lineStartMs.toString(),
                        endTimeMs = (lineStartMs + lineDurMs).toString(),
                        syllables = listOf(),
                        words = plain,
                    ),
                )
            }
            continue
        }

        val tokens = ArrayList<Pair<Long, StringBuilder>>(wordMatches.size)
        var prevEndedWithSpace = false
        for (wm in wordMatches) {
            val wordStartMs = wm.groupValues[1].toLongOrNull() ?: lineStartMs
            val rawSlice = decodeHtmlEntities(wm.groupValues[4])
            val trimmedSlice = rawSlice.trim()
            if (trimmedSlice.isEmpty()) {
                if (rawSlice.any { it.isWhitespace() }) prevEndedWithSpace = true
                continue
            }
            val startsWithSpace = rawSlice.first().isWhitespace()
            val firstChar = trimmedSlice.first()
            val prevLastChar = tokens.lastOrNull()?.second?.lastOrNull()
            val bothAsciiWord =
                prevLastChar != null &&
                    firstChar.code < 0x0250 &&
                    prevLastChar.code < 0x0250 &&
                    (firstChar.isLetterOrDigit() || firstChar == '\'' || firstChar == '’') &&
                    (prevLastChar.isLetterOrDigit() || prevLastChar == '\'' || prevLastChar == '’')

            val shouldMergeIntoPrevious =
                tokens.isNotEmpty() && !prevEndedWithSpace && !startsWithSpace && bothAsciiWord
            if (shouldMergeIntoPrevious) {
                tokens.last().second.append(trimmedSlice)
            } else {
                tokens.add(wordStartMs to StringBuilder(trimmedSlice))
            }
            prevEndedWithSpace = rawSlice.last().isWhitespace()
        }

        if (tokens.isEmpty()) continue
        wordTimedLineCount++
        if (tokens.size >= 2) {
            multiWordLineCount++
        }
        val lineWords =
            tokens.joinToString(" ") { (ms, sb) ->
                "<${formatMsToLrc(ms)}>$sb"
            }
        parsedLines.add(
            Lyrics.LyricsX.Line(
                startTimeMs = lineStartMs.toString(),
                endTimeMs = (lineStartMs + lineDurMs).toString(),
                syllables = listOf(),
                words = lineWords,
            ),
        )
    }

    val sorted = parsedLines.sortedBy { it.startTimeMs.toLongOrNull() ?: 0L }
    val isRichSynced = multiWordLineCount >= 1 && wordTimedLineCount >= 2
    return Lyrics(
        lyrics =
            Lyrics.LyricsX(
                lines = sorted,
                syncType = if (isRichSynced) "RICH_SYNCED" else "LINE_SYNCED",
            ),
    )
}


private val TTML_P_OPEN_REGEX = Regex("""<p(?=\s|>)([^>]*)>""", RegexOption.IGNORE_CASE)
private val TTML_P_CLOSE_REGEX = Regex("""</p\s*>""", RegexOption.IGNORE_CASE)
private val TTML_SPAN_TAG_REGEX = Regex("""<(/?)span(?=\s|>|/)([^>]*)>""", RegexOption.IGNORE_CASE)
private val TTML_BEGIN_ATTR_REGEX = Regex("""\bbegin\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val TTML_END_ATTR_REGEX = Regex("""\bend\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val TTML_IGNORED_ROLE_REGEX =
    Regex(
        """\b(?:(?:ttm:)?role\s*=\s*["']\s*(?:x-translation|x-roman|x-credit|credit|x-meta|x-header|x-lyricist|x-composer|x-songwriter)\s*["']|itunes:songPart\s*=\s*["']\s*credit\s*["'])""",
        RegexOption.IGNORE_CASE,
    )
private val TTML_IGNORED_SPAN_REGEX =
    Regex(
        """<span\b[^>]*\b(?:ttm:)?role\s*=\s*["']\s*(?:x-translation|x-roman|x-credit|credit|x-meta|x-header|x-lyricist|x-composer|x-songwriter)\s*["'][^>]*>[\s\S]*?</span\s*>""",
        RegexOption.IGNORE_CASE,
    )
private val TTML_BR_TAG_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
private val TTML_ANY_TAG_REGEX = Regex("""<[^>]*>""")

private class TtmlSpanFrame(
    val openTagStartOffset: Int,
    val openEndOffset: Int,
    val beginMs: Long?,
    val endMs: Long?,
    val ignored: Boolean,
    var hasChildSpan: Boolean = false,
)

private data class TtmlLeafSpan(
    val rawStartOffset: Int,
    val openEndOffset: Int,
    val closeStartOffset: Int,
    val rawEndOffset: Int,
    val beginMs: Long,
    val endMs: Long?,
)

private fun extractTtmlLeafSpans(innerContent: String): List<TtmlLeafSpan> {
    if ("span" !in innerContent.lowercase()) return emptyList()
    val leaves = ArrayList<TtmlLeafSpan>()
    val stack = ArrayList<TtmlSpanFrame>()
    var ignoredDepth = 0

    for (tagMatch in TTML_SPAN_TAG_REGEX.findAll(innerContent)) {
        val isClosing = tagMatch.groupValues[1].isNotEmpty()
        val rawTail = tagMatch.groupValues[2]
        if (!isClosing) {
            val isSelfClosing = rawTail.trimEnd().endsWith("/")
            val hasIgnoredRole = TTML_IGNORED_ROLE_REGEX.containsMatchIn(rawTail)
            if (!hasIgnoredRole && stack.isNotEmpty() && ignoredDepth == 0) {
                stack.last().hasChildSpan = true
            }
            if (isSelfClosing) continue

            val spanIgnored = hasIgnoredRole || ignoredDepth > 0
            if (spanIgnored) ignoredDepth++
            val beginMs =
                if (!spanIgnored) {
                    TTML_BEGIN_ATTR_REGEX.find(rawTail)?.groupValues?.get(1)?.let(::parseTtmlTime)
                } else {
                    null
                }
            val endMs =
                if (!spanIgnored) {
                    TTML_END_ATTR_REGEX.find(rawTail)?.groupValues?.get(1)?.let(::parseTtmlTime)
                } else {
                    null
                }
            stack.add(
                TtmlSpanFrame(
                    openTagStartOffset = tagMatch.range.first,
                    openEndOffset = tagMatch.range.last + 1,
                    beginMs = beginMs,
                    endMs = endMs,
                    ignored = spanIgnored,
                ),
            )
        } else if (stack.isNotEmpty()) {
            val frame = stack.removeAt(stack.lastIndex)
            if (frame.ignored) {
                if (ignoredDepth > 0) ignoredDepth--
                continue
            }
            if (!frame.hasChildSpan && frame.beginMs != null) {
                leaves.add(
                    TtmlLeafSpan(
                        rawStartOffset = frame.openTagStartOffset,
                        openEndOffset = frame.openEndOffset,
                        closeStartOffset = tagMatch.range.first,
                        rawEndOffset = tagMatch.range.last + 1,
                        beginMs = frame.beginMs,
                        endMs = frame.endMs,
                    ),
                )
            }
        }
    }
    return leaves
}

/**
 * Parse TTML (Timed Text Markup Language) lyrics from BetterLyrics.
 * Supports both line-synced and word-by-word synced lyrics.
 *
 * TTML format: `<p begin="M:SS.mmm" end="M:SS.mmm">` contains `<span begin="..." end="...">word</span>`
 * If spans with timing exist → word-by-word (RICH_SYNCED)
 * If no spans → line-synced (LINE_SYNCED)
 */
fun parseTtmlLyrics(data: String): Lyrics {
    val linesLyrics = ArrayList<Lyrics.LyricsX.Line>()
    var hasWordTiming = false

    for (pOpen in TTML_P_OPEN_REGEX.findAll(data)) {
        val attrs = pOpen.groupValues[1]
        if (attrs.trimEnd().endsWith("/")) continue
        if (TTML_IGNORED_ROLE_REGEX.containsMatchIn(attrs)) continue

        val pClose = TTML_P_CLOSE_REGEX.find(data, pOpen.range.last + 1) ?: continue
        val innerContent = data.substring(pOpen.range.last + 1, pClose.range.first)

        val attrBegin = TTML_BEGIN_ATTR_REGEX.find(attrs)?.groupValues?.get(1)?.let(::parseTtmlTime)
        val attrEnd = TTML_END_ATTR_REGEX.find(attrs)?.groupValues?.get(1)?.let(::parseTtmlTime)

        val spans = extractTtmlLeafSpans(innerContent)
        if (spans.isNotEmpty()) {
            val tokens = ArrayList<Pair<Long, StringBuilder>>(spans.size + 4)
            var lastRawOffset = 0
            var lastSpanEndedWithSpace = false
            var minSpanBegin = Long.MAX_VALUE
            var maxSpanEnd = 0L
            var prevSpanEndOrBegin: Long? = null

            fun extractGapText(rawGap: String): String {
                val withoutIgnored = TTML_IGNORED_SPAN_REGEX.replace(rawGap, "")
                val withSpaces = TTML_BR_TAG_REGEX.replace(withoutIgnored, " ")
                return decodeHtmlEntities(TTML_ANY_TAG_REGEX.replace(withSpaces, ""))
            }

            fun appendUntimedFragment(
                fragment: String,
                defaultBeginMs: Long,
            ) {
                if (fragment.trim().isEmpty()) return
                val parts = fragment.trim().split(MULTI_SPACE_REGEX).filter { it.isNotEmpty() }
                if (parts.isEmpty()) return
                val startsAttached = !fragment.first().isWhitespace() && tokens.isNotEmpty() && !lastSpanEndedWithSpace
                parts.forEachIndexed { index, part ->
                    if (index == 0 && startsAttached) {
                        tokens.last().second.append(part)
                    } else {
                        tokens.add(defaultBeginMs to StringBuilder(part))
                    }
                }
                lastSpanEndedWithSpace = fragment.lastOrNull()?.isWhitespace() == true
            }

            for (span in spans) {
                if (span.beginMs < minSpanBegin) minSpanBegin = span.beginMs
                if (span.endMs != null && span.endMs > maxSpanEnd) maxSpanEnd = span.endMs

                val gapRaw =
                    if (lastRawOffset <= span.rawStartOffset) {
                        innerContent.substring(lastRawOffset, span.rawStartOffset)
                    } else {
                        ""
                    }
                val gapPlain = extractGapText(gapRaw)
                if (gapPlain.trim().isNotEmpty()) {
                    appendUntimedFragment(gapPlain, span.beginMs)
                } else if (gapPlain.any { it.isWhitespace() } || TTML_BR_TAG_REGEX.containsMatchIn(gapRaw)) {
                    lastSpanEndedWithSpace = true
                }

                val rawSlice = TTML_BR_TAG_REGEX.replace(innerContent.substring(span.openEndOffset, span.closeStartOffset), " ")
                val plain = decodeHtmlEntities(TTML_ANY_TAG_REGEX.replace(rawSlice, ""))
                val trimmed = plain.trim()

                if (trimmed.isEmpty()) {
                    if (plain.any { it.isWhitespace() }) {
                        lastSpanEndedWithSpace = true
                    }
                    lastRawOffset = span.rawEndOffset
                    prevSpanEndOrBegin = span.endMs ?: span.beginMs
                    continue
                }

                val startsWithSpace = plain.firstOrNull()?.isWhitespace() == true
                val isSeparateWord = tokens.isEmpty() || lastSpanEndedWithSpace || startsWithSpace

                if (isSeparateWord) {
                    tokens.add(span.beginMs to StringBuilder(trimmed))
                } else {
                    tokens.last().second.append(trimmed)
                }
                lastSpanEndedWithSpace = plain.lastOrNull()?.isWhitespace() == true
                lastRawOffset = span.rawEndOffset
                prevSpanEndOrBegin = span.endMs ?: span.beginMs
            }

            if (lastRawOffset < innerContent.length) {
                val tailPlain = extractGapText(innerContent.substring(lastRawOffset))
                val tailTs = prevSpanEndOrBegin ?: attrEnd ?: attrBegin ?: spans.last().beginMs
                if (tailPlain.trim().isNotEmpty()) {
                    appendUntimedFragment(tailPlain, tailTs)
                }
            }

            val lineBegin = attrBegin ?: if (minSpanBegin != Long.MAX_VALUE) minSpanBegin else null
            val lineEnd = attrEnd ?: if (maxSpanEnd > 0L) maxSpanEnd else lineBegin ?: 0L
            if (lineBegin != null && tokens.isNotEmpty()) {
                hasWordTiming = true
                val words =
                    tokens.joinToString(" ") { (startMs, text) ->
                        "<${formatMsToLrc(startMs)}>$text"
                    }
                linesLyrics.add(
                    Lyrics.LyricsX.Line(
                        startTimeMs = lineBegin.toString(),
                        endTimeMs = lineEnd.toString(),
                        syllables = listOf(),
                        words = words,
                    ),
                )
            } else if (lineBegin != null) {
                val withoutIgnored = TTML_IGNORED_SPAN_REGEX.replace(innerContent, "")
                val withLineSpaces = TTML_BR_TAG_REGEX.replace(withoutIgnored, " ")
                val plainText = decodeHtmlEntities(TTML_ANY_TAG_REGEX.replace(withLineSpaces, "")).trim()
                if (plainText.isNotBlank()) {
                    linesLyrics.add(
                        Lyrics.LyricsX.Line(
                            startTimeMs = lineBegin.toString(),
                            endTimeMs = lineEnd.toString(),
                            syllables = listOf(),
                            words = plainText,
                        ),
                    )
                }
            }
        } else if (attrBegin != null) {
            val withoutIgnored = TTML_IGNORED_SPAN_REGEX.replace(innerContent, "")
            val withLineSpaces = TTML_BR_TAG_REGEX.replace(withoutIgnored, " ")
            val plainText = decodeHtmlEntities(TTML_ANY_TAG_REGEX.replace(withLineSpaces, "")).trim()
            if (plainText.isNotBlank()) {
                linesLyrics.add(
                    Lyrics.LyricsX.Line(
                        startTimeMs = attrBegin.toString(),
                        endTimeMs = (attrEnd ?: attrBegin).toString(),
                        syllables = listOf(),
                        words = plainText,
                    ),
                )
            }
        }
    }

    val sortedLines = linesLyrics.sortedBy { it.startTimeMs.toLongOrNull() ?: 0L }

    return Lyrics(
        lyrics =
            Lyrics.LyricsX(
                lines = sortedLines,
                syncType = if (hasWordTiming) "RICH_SYNCED" else "LINE_SYNCED",
            ),
    )
}

private val TTML_TRANSLATION_BLOCK_REGEX =
    Regex("""<translation\b([^>]*)>([\s\S]*?)</translation\s*>""", RegexOption.IGNORE_CASE)
private val TTML_TEXT_FOR_REGEX =
    Regex("""<text\b[^>]*\bfor\s*=\s*["']([^"']+)["'][^>]*>([\s\S]*?)</text\s*>""", RegexOption.IGNORE_CASE)
private val TTML_XML_LANG_REGEX = Regex("""\bxml:lang\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val TTML_ITUNES_KEY_REGEX = Regex("""\bitunes:key\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val TTML_INLINE_TRANSLATION_SPAN_REGEX =
    Regex(
        """<span\b([^>]*\b(?:ttm:)?role\s*=\s*["']\s*x-translation\s*["'][^>]*)>([\s\S]*?)</span\s*>""",
        RegexOption.IGNORE_CASE,
    )

private fun cleanTtmlTranslationText(raw: String): String {
    val withSpaces = TTML_BR_TAG_REGEX.replace(raw, " ")
    return decodeHtmlEntities(TTML_ANY_TAG_REGEX.replace(withSpaces, ""))
        .replace(MULTI_SPACE_REGEX, " ")
        .trim()
}

/**
 * Extracts the native (human, editorial) translation embedded in Apple Music style TTML, as served by
 * Paxsenix / BetterLyrics. Two layouts are supported:
 *
 * 1. `<head><metadata><iTunesMetadata><translations><translation xml:lang="pt-BR"><text for="L1">…</text>`
 *    linked to `<p itunes:key="L1">` lines in `<body>`.
 * 2. Inline `<span ttm:role="x-translation" xml:lang="pt-BR">…</span>` inside each `<p>`.
 *
 * Returns translations keyed by line begin time (ms), computed exactly like [parseTtmlLyrics]
 * (`<p begin>` or the earliest timed word span), or an empty map when no translation matches the
 * base language of [targetLanguage]. `pt` targets prefer `pt-BR` over `pt-PT`.
 */
fun extractTtmlEmbeddedTranslation(
    ttml: String,
    targetLanguage: String,
): Map<Long, String> {
    val normalizedTarget = targetLanguage.trim().replace('_', '-').lowercase()
    val targetBase = normalizedTarget.substringBefore('-')
    if (targetBase.isEmpty() || "translation" !in ttml.lowercase()) return emptyMap()

    fun languageScore(lang: String): Int {
        val norm = lang.trim().replace('_', '-').lowercase()
        if (norm.substringBefore('-') != targetBase) return 0
        return when {
            norm == normalizedTarget -> 3
            targetBase == "pt" && norm == "pt-br" -> 2
            else -> 1
        }
    }

    // Layout 1: <iTunesMetadata><translations> head block.
    var headTranslations: Map<String, String> = emptyMap()
    var headScore = 0
    for (block in TTML_TRANSLATION_BLOCK_REGEX.findAll(ttml)) {
        val lang = TTML_XML_LANG_REGEX.find(block.groupValues[1])?.groupValues?.get(1) ?: continue
        val score = languageScore(lang)
        if (score <= headScore) continue
        val byKey = LinkedHashMap<String, String>()
        TTML_TEXT_FOR_REGEX.findAll(block.groupValues[2]).forEach { match ->
            val text = cleanTtmlTranslationText(match.groupValues[2])
            if (text.isNotEmpty()) byKey[match.groupValues[1].trim()] = text
        }
        if (byKey.isNotEmpty()) {
            headTranslations = byKey
            headScore = score
        }
    }

    val result = LinkedHashMap<Long, String>()
    for (pOpen in TTML_P_OPEN_REGEX.findAll(ttml)) {
        val attrs = pOpen.groupValues[1]
        if (attrs.trimEnd().endsWith("/")) continue
        if (TTML_IGNORED_ROLE_REGEX.containsMatchIn(attrs)) continue
        val pClose = TTML_P_CLOSE_REGEX.find(ttml, pOpen.range.last + 1) ?: continue
        val innerContent = ttml.substring(pOpen.range.last + 1, pClose.range.first)

        val begin =
            TTML_BEGIN_ATTR_REGEX.find(attrs)?.groupValues?.get(1)?.let(::parseTtmlTime)
                ?: extractTtmlLeafSpans(innerContent).minOfOrNull { it.beginMs }
                ?: continue

        val headText =
            TTML_ITUNES_KEY_REGEX
                .find(attrs)
                ?.groupValues
                ?.get(1)
                ?.trim()
                ?.let { headTranslations[it] }

        // Layout 2: inline x-translation span(s) inside the <p>.
        var inlineText: String? = null
        var inlineScore = 0
        for (span in TTML_INLINE_TRANSLATION_SPAN_REGEX.findAll(innerContent)) {
            val lang = TTML_XML_LANG_REGEX.find(span.groupValues[1])?.groupValues?.get(1) ?: continue
            val score = languageScore(lang)
            if (score <= inlineScore) continue
            val text = cleanTtmlTranslationText(span.groupValues[2])
            if (text.isNotEmpty()) {
                inlineText = text
                inlineScore = score
            }
        }

        val chosen = headText ?: inlineText ?: continue
        result[begin] = chosen
    }
    return result
}

/**
 * Parse TTML time format to milliseconds.
 * Supports: "M:SS.mmm", "MM:SS.mmm", "H:MM:SS.mmm", "SS.mmm"
 */
private fun parseTtmlTime(time: String): Long {
    val parts = time.split(":")
    return when (parts.size) {
        3 -> {
            val hours = parts[0].toLongOrNull() ?: 0L
            val minutes = parts[1].toLongOrNull() ?: 0L
            val secParts = parts[2].split(".")
            val seconds = secParts[0].toLongOrNull() ?: 0L
            val millis = parseMillisPart(secParts.getOrNull(1))
            hours * 3_600_000L + minutes * 60_000L + seconds * 1000L + millis
        }
        2 -> {
            val minutes = parts[0].toLongOrNull() ?: 0L
            val secParts = parts[1].split(".")
            val seconds = secParts[0].toLongOrNull() ?: 0L
            val millis = parseMillisPart(secParts.getOrNull(1))
            minutes * 60_000L + seconds * 1000L + millis
        }
        else -> {
            val secParts = time.split(".")
            val seconds = secParts[0].toLongOrNull() ?: 0L
            val millis = parseMillisPart(secParts.getOrNull(1))
            seconds * 1000L + millis
        }
    }
}

private fun parseMillisPart(part: String?): Long {
    if (part.isNullOrEmpty()) return 0L
    val value = part.toLongOrNull() ?: return 0L
    return when (part.length) {
        1 -> value * 100
        2 -> value * 10
        3 -> value
        else -> value
    }
}

private fun formatMsToLrc(ms: Long): String {
    val minutes = ms / 60_000L
    val seconds = (ms % 60_000L) / 1000L
    val centis = (ms % 1000L) / 10L
    val m = if (minutes < 10) "0$minutes" else "$minutes"
    val s = if (seconds < 10) "0$seconds" else "$seconds"
    val c = if (centis < 10) "0$centis" else "$centis"
    return "$m:$s.$c"
}

fun parseUnsyncedLyrics(data: String): Lyrics {
    if (data.isBlank()) {
        return Lyrics(
            lyrics =
                Lyrics.LyricsX(
                    lines = emptyList(),
                    syncType = "UNSYNCED",
                ),
        )
    }
    val lines = data.lines()
    val linesLyrics = ArrayList<Lyrics.LyricsX.Line>(lines.size)
    lines.forEach { line ->
        val cleaned =
            if (line.isBlank()) {
                ""
            } else {
                cleanInlineLyricText(decodeHtmlEntities(line))
            }
        linesLyrics.add(
            Lyrics.LyricsX.Line(
                endTimeMs = "0",
                startTimeMs = "0",
                syllables = listOf(),
                words = cleaned,
            ),
        )
    }
    return Lyrics(
        lyrics =
            Lyrics.LyricsX(
                lines = linesLyrics,
                syncType = "UNSYNCED",
            ),
    )
}

data class EmbeddedLyricsMetadata(
    val title: String? = null,
    val artist: String? = null,
    val durationSeconds: Int? = null,
)

private val TTML_META_TITLE_REGEX = Regex("""<ttm:title\b[^>]*>(.*?)</ttm:title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val TTML_META_AGENT_PERSON_REGEX =
    Regex(
        """<ttm:agent\b[^>]*type\s*=\s*["']person["'][^>]*>.*?<ttm:name\b[^>]*>(.*?)</ttm:name>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
private val TTML_BODY_DUR_REGEX = Regex("""<body\b[^>]*\bdur\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

fun extractLrcEmbeddedMetadata(data: String?): EmbeddedLyricsMetadata {
    if (data.isNullOrBlank()) return EmbeddedLyricsMetadata()
    var title: String? = null
    var artist: String? = null
    var durationSec: Int? = null

    for (rawLine in data.lineSequence()) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) continue
        val match = LRC_ID_TAG_REGEX.matchEntire(trimmed) ?: continue
        val key = match.groupValues[1].trim().lowercase()
        val value = decodeHtmlEntities(match.groupValues[2]).trim()
        if (value.isEmpty()) continue
        when (key) {
            "ti", "title" -> if (title == null) title = value
            "ar", "artist" -> if (artist == null) artist = value
            "length" -> {
                if (durationSec == null) {
                    val sec = parseTtmlDurationSeconds(value)
                    if (sec != null && sec > 0) durationSec = sec
                }
            }
        }
        if (title != null && artist != null && durationSec != null) break
    }
    return EmbeddedLyricsMetadata(title = title, artist = artist, durationSeconds = durationSec)
}

fun extractTtmlEmbeddedMetadata(ttml: String?): EmbeddedLyricsMetadata {
    if (ttml.isNullOrBlank()) return EmbeddedLyricsMetadata()
    val rawTitle =
        TTML_META_TITLE_REGEX
            .find(ttml)
            ?.groupValues
            ?.get(1)
            ?.let { decodeHtmlEntities(it.replace(Regex("<[^>]+>"), "").trim()) }
            ?.takeIf { it.isNotEmpty() }
    val rawArtist =
        TTML_META_AGENT_PERSON_REGEX
            .find(ttml)
            ?.groupValues
            ?.get(1)
            ?.let { decodeHtmlEntities(it.replace(Regex("<[^>]+>"), "").trim()) }
            ?.takeIf { it.isNotEmpty() }
    val durationSec =
        TTML_BODY_DUR_REGEX
            .find(ttml)
            ?.groupValues
            ?.get(1)
            ?.let(::parseTtmlDurationSeconds)
    return EmbeddedLyricsMetadata(
        title = rawTitle,
        artist = rawArtist,
        durationSeconds = durationSec,
    )
}

private fun parseTtmlDurationSeconds(raw: String): Int? {
    val cleaned = raw.trim()
    if (cleaned.isEmpty()) return null
    if (cleaned.endsWith("ms", ignoreCase = true)) {
        val ms = cleaned.dropLast(2).trim().toDoubleOrNull() ?: return null
        return (ms / 1000.0).toInt().takeIf { it > 0 }
    }
    if (cleaned.endsWith("s", ignoreCase = true) && ':' !in cleaned) {
        val sec = cleaned.dropLast(1).trim().toDoubleOrNull() ?: return null
        return sec.toInt().takeIf { it > 0 }
    }
    val ms = parseTtmlTime(cleaned)
    return (ms / 1000L).toInt().takeIf { it > 0 }
}

private val PAXS_JSON =
    Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

fun parsePaxsenixLyrics(payload: PaxsenixLyricsResponse): Lyrics? {
    if (payload.type.equals("None", ignoreCase = true)) {
        return payload.plain?.takeIf { it.isNotBlank() }?.let { parseUnsyncedLyrics(it) }
    }

    payload.ttmlContent?.takeIf { it.isNotBlank() }?.let { ttml ->
        val parsed = parseTtmlLyrics(ttml)
        if (!parsed.lyrics?.lines.isNullOrEmpty()) return parsed
    }

    payload.elrcMultiPerson?.takeIf { it.isNotBlank() }?.let { elrc ->
        parsePaxsenixElrc(elrc)?.let { return it }
    }

    payload.elrc?.takeIf { it.isNotBlank() }?.let { elrc ->
        parsePaxsenixElrc(elrc)?.let { return it }
    }

    if (payload.content.isNotEmpty()) {
        val parsedContent = parsePaxsenixContentLines(payload)
        if (parsedContent != null) return parsedContent
    }

    return payload.plain
        ?.takeIf { it.isNotBlank() }
        ?.let { parseUnsyncedLyrics(it) }
        ?.takeIf { !it.lyrics?.lines.isNullOrEmpty() }
}

private fun parsePaxsenixElrc(rawElrc: String): Lyrics? {
    val cleaned =
        rawElrc
            .lineSequence()
            .map { VOICE_MARKER_REGEX.replace(it, "") }
            .joinToString("\n")
    if (RICH_SYNC_WORD_TAG_REGEX.containsMatchIn(cleaned)) {
        val rich = parseRichSyncLyrics(cleaned)
        if (!rich.lyrics?.lines.isNullOrEmpty()) return rich
    }
    val synced = parseSyncedLyrics(cleaned)
    if (!synced.lyrics?.lines.isNullOrEmpty()) return synced
    return null
}

private fun parsePaxsenixContentLines(payload: PaxsenixLyricsResponse): Lyrics? {
    val parsedLines = ArrayList<Lyrics.LyricsX.Line>(payload.content.size)
    var hasWordTiming = false

    for (entry in payload.content) {
        val startMs = entry.timestamp?.coerceAtLeast(0L) ?: continue
        val endMs = (entry.endtime ?: startMs).coerceAtLeast(startMs)
        when (val textEl = entry.text) {
            is JsonPrimitive -> {
                val cleanText = cleanInlineLyricText(decodeHtmlEntities(textEl.content))
                if (cleanText.isNotBlank()) {
                    parsedLines.add(
                        Lyrics.LyricsX.Line(
                            startTimeMs = startMs.toString(),
                            endTimeMs = endMs.toString(),
                            syllables = listOf(),
                            words = cleanText,
                        ),
                    )
                }
            }
            is JsonArray -> {
                val syllables =
                    textEl.mapNotNull { item ->
                        runCatching { PAXS_JSON.decodeFromJsonElement<PaxsenixSyllable>(item) }.getOrNull()
                    }
                val tokens = ArrayList<Pair<Long, StringBuilder>>(syllables.size)
                var prevEndedWithSpace = true
                for (syllable in syllables) {
                    val raw = decodeHtmlEntities(syllable.text)
                    val trimmed = raw.trim()
                    if (trimmed.isEmpty()) {
                        if (raw.any { it.isWhitespace() }) prevEndedWithSpace = true
                        continue
                    }
                    val ts = (syllable.timestamp ?: startMs).coerceAtLeast(0L)
                    val startsWithSpace = raw.firstOrNull()?.isWhitespace() == true
                    val isPart = syllable.part == true
                    if (tokens.isEmpty() || (!isPart && (prevEndedWithSpace || startsWithSpace))) {
                        tokens.add(ts to StringBuilder(trimmed))
                    } else {
                        tokens.last().second.append(trimmed)
                    }
                    prevEndedWithSpace = raw.lastOrNull()?.isWhitespace() == true || !isPart
                }
                if (tokens.isNotEmpty()) {
                    hasWordTiming = true
                    val words =
                        tokens.joinToString(" ") { (ts, sb) ->
                            "<${formatMsToLrc(ts)}>$sb"
                        }
                    parsedLines.add(
                        Lyrics.LyricsX.Line(
                            startTimeMs = startMs.toString(),
                            endTimeMs = endMs.toString(),
                            syllables = listOf(),
                            words = words,
                        ),
                    )
                }
            }
            else -> Unit
        }
    }

    if (parsedLines.isEmpty()) return null
    val sorted = parsedLines.sortedBy { it.startTimeMs.toLongOrNull() ?: 0L }
    return Lyrics(
        lyrics =
            Lyrics.LyricsX(
                lines = sorted,
                syncType = if (hasWordTiming) "RICH_SYNCED" else "LINE_SYNCED",
            ),
    )
}