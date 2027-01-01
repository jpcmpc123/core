package com.maxrave.domain.lyrics

import com.maxrave.domain.data.model.metadata.Line
import com.maxrave.domain.data.model.metadata.Lyrics

private const val HEADER_TITLE_ARTIST_MAX_TIME_MS = 15_000L
private const val HEADER_PAIR_MAX_TIME_MS = 5_000L
private const val STANDALONE_TITLE_LINE0_MAX_TIME_MS = 3_000L
private val TITLE_LYRICS_SUFFIX_REGEX = Regex("""\s+(?:lyrics?|letra)\s*$""", RegexOption.IGNORE_CASE)
private const val HEAD_SCAN_LIMIT = 4
private const val CREDIT_HEAD_SCAN_LIMIT = 5
private const val CREDIT_TAIL_SCAN_LIMIT = 2

private val RICH_SYNC_TIME_TAG_REGEX = Regex("""<\d{1,3}:\d{2}(?:[.:]\d{1,3})?>""")
private val MULTI_SPACE_REGEX = Regex("""\s+""")
private val NOISE_SUFFIX_REGEX =
    Regex(
        """\s*[\(\[](?:official\s*(?:music\s*)?(?:video|audio|lyric\s*video|visualizer)|lyrics?|hd|4k|remastered(?:\s+\d{4})?|explicit|clean|radio\s*edit|single\s*version|album\s*version|feat\.?[^\)\]]*|ft\.?[^\)\]]*)[\)\]]""",
        RegexOption.IGNORE_CASE,
    )
private val FEAT_TAIL_REGEX = Regex("""\s+(?:feat\.?|ft\.?|featuring)\s+.*$""", RegexOption.IGNORE_CASE)
private val TITLE_ARTIST_SEPARATORS = listOf(" - ", " – ", " — ", " － ", " | ", " / ", " ／ ", " • ", " : ", " ： ")
private val PAREN_GROUP_REGEX = Regex("""[\(\[（［]([^\)\]）］]+)[\)\]）］]""")
private val ARTIST_SPLIT_CHARS_REGEX = Regex("""[,&•/／・、;]""")
private const val INTRO_CREDIT_MAX_TIME_MS = 15_000L
private const val INTRO_CREDIT_MIN_VOCAL_GAP_MS = 5_000L
private const val REF_STRIP_MAX_INTRO_TIME_MS = 25_000L
private const val REF_STRIP_MAX_LEADING_LINES = 3
private val NON_SUNG_SECTION_MARKERS =
    setOf("intro", "instrumental", "interlude", "outro", "verse", "chorus", "bridge", "solo")

private val EXPLICIT_CREDIT_PREFIXES =
    listOf(
        "lyrics by:",
        "lyrics by ",
        "lyric by:",
        "lyric by ",
        "lyricist:",
        "lyricist ",
        "songwriter:",
        "songwriter ",
        "written by:",
        "written by ",
        "composed by:",
        "composed by ",
        "composer:",
        "composer ",
        "lyrics & music",
        "words & music",
        "lyrics and music",
        "words and music",
        "produced by:",
        "produced by ",
        "producer:",
        "producer ",
        "arranged by:",
        "arranged by ",
        "arrangement:",
        "arranger:",
        "arranger ",
        "mixing:",
        "mastering:",
        "performed by:",
        "performed by ",
        "vocals by:",
        "vocals by ",
        "words by:",
        "words by ",
        "music by:",
        "music by ",
        "synced by:",
        "synced by ",
        "lrc by:",
        "lrc by ",
        "source:",
        "fonte:",
        "letra:",
        "letra por:",
        "letra por ",
        "letra e música:",
        "letra e musica:",
        "composição:",
        "composicao:",
        "compositor:",
        "intérprete:",
        "interprete:",
        "produção:",
        "producao:",
        "tradução por:",
        "traducao por:",
        "title:",
        "artist:",
        "album:",
        "作词",
        "作詞",
        "作詩",
        "補作詞",
        "訳詞",
        "作曲",
        "補作曲",
        "编曲",
        "編曲",
        "制作",
        "製作",
        "プロデューサー",
        "演唱",
        "演奏",
        "収録",
        "歌词",
        "歌詞",
        "词：",
        "词:",
        "詞：",
        "詞:",
        "詞/",
        "詞／",
        "曲：",
        "曲:",
        "曲/",
        "曲／",
        "歌：",
        "歌:",
        "唄：",
        "唄:",
    )

private val DESCRIPTION_CREDIT_LINE_REGEX =
    Regex(
        """^\s*(?:composer\s+lyricist|lyricist|composer|writer|author|arranger|producer|letra|composi[çc][ãa]o|compositor|作詞|作詩|作曲|編曲)\s*[:：]\s*(.+)$""",
        RegexOption.IGNORE_CASE,
    )
private val CREDIT_NAME_SPLIT_REGEX = Regex("""[,/&•／・、;]|\band\b|\be\b""", RegexOption.IGNORE_CASE)

/**
 * Strips leading/trailing metadata header lines (e.g. `Manic Pixie Dream Girl - EASHA` at 00:00,
 * bilingual headers like `少女A (Young Girl A) - 椎名もた (ぽわぽわP) / 鏡音鈴 (鏡音リン)`,
 * consecutive `Title` / `Artist` header pairs, or `Lyrics by:` / `作詞:` / `三浦徳子` credits)
 * that community LRC/RichSync providers sometimes embed as timed lines.
 *
 * Designed to run off the Main thread in `Dispatchers.Default` and be strictly conservative so real
 * sung choruses that happen to contain the song title are never removed.
 */
object LyricsHeaderSanitizer {
    /**
     * Extracts individual songwriter / lyricist / composer names from YouTube Music's
     * auto-generated track description (`Composer Lyricist: ...`, `Lyricist: ...`, etc.).
     */
    fun extractCreditNamesFromDescription(description: String?): Set<String> {
        if (description.isNullOrBlank()) return emptySet()
        val names = LinkedHashSet<String>(4)
        for (rawLine in description.lineSequence()) {
            val match = DESCRIPTION_CREDIT_LINE_REGEX.matchEntire(rawLine.trim()) ?: continue
            val payload = match.groupValues[1].trim()
            if (payload.isEmpty()) continue
            normalizeComparable(payload).takeIf { it.length >= 2 }?.let(names::add)
            CREDIT_NAME_SPLIT_REGEX.split(payload).forEach { part ->
                val cleaned = normalizeComparable(part)
                if (cleaned.length >= 2) {
                    names.add(cleaned)
                }
            }
        }
        return names
    }

    fun sanitize(
        lyrics: Lyrics,
        songTitle: String?,
        artistName: String?,
        extraCreditNames: Set<String> = emptySet(),
    ): Lyrics {
        val originalLines = lyrics.lines
        if (originalLines.isNullOrEmpty() || originalLines.size <= 1) return lyrics

        val titleVariants = extractTitleVariants(songTitle.orEmpty())
        val primaryArtists = splitArtists(artistName.orEmpty())
        val normalizedCredits =
            extraCreditNames
                .asSequence()
                .map(::normalizeComparable)
                .filter { it.length >= 2 }
                .toSet()
        val isUnsynced = lyrics.syncType != "LINE_SYNCED" && lyrics.syncType != "RICH_SYNCED"

        val dropIndices = HashSet<Int>(4)
        val plainTexts =
            originalLines.map { line ->
                stripRichSyncTags(line.words)
            }
        val lineFrequency =
            plainTexts
                .asSequence()
                .map(::normalizeComparable)
                .filter { it.isNotEmpty() }
                .groupingBy { it }
                .eachCount()

        // 1. Consecutive [Title, Artist] or [Artist, Title] pair at the very start (<= 5s),
        // or standalone line 0 matching the song title / "<Title> Lyrics" at <= 3000ms (with
        // optional line 1 artist) when it does not repeat immediately as a real sung hook/chorus.
        if (titleVariants.isNotEmpty() && originalLines.size >= 2) {
            val t0 = originalLines[0].startTimeMs.toLongOrNull() ?: 0L
            val t1 = originalLines[1].startTimeMs.toLongOrNull() ?: 0L
            val p0IsTitle = matchesTitleOrTitleLyrics(plainTexts[0], titleVariants)
            val p1IsArtist = primaryArtists.isNotEmpty() && matchesAnyArtistText(plainTexts[1], primaryArtists)
            val p0IsArtist = primaryArtists.isNotEmpty() && matchesAnyArtistText(plainTexts[0], primaryArtists)
            val p1IsTitle = matchesTitleOrTitleLyrics(plainTexts[1], titleVariants)

            if (originalLines.size >= 3 &&
                (isUnsynced || (t0 <= HEADER_PAIR_MAX_TIME_MS && t1 <= HEADER_PAIR_MAX_TIME_MS)) &&
                ((p0IsTitle && p1IsArtist) || (p0IsArtist && p1IsTitle))
            ) {
                dropIndices.add(0)
                dropIndices.add(1)
            } else if (p0IsTitle && (isUnsynced || t0 <= STANDALONE_TITLE_LINE0_MAX_TIME_MS)) {
                val p0Norm = normalizeComparable(plainTexts[0])
                val hasExplicitLyricsSuffix = TITLE_LYRICS_SUFFIX_REGEX.containsMatchIn(plainTexts[0].trim())
                val looksLikeSyncedIntroHeader =
                    isUnsynced ||
                        hasExplicitLyricsSuffix ||
                        (originalLines.size >= 3 && (t0 == 0L || (t1 - t0) >= 4_000L))
                val repeatsImmediately =
                    (1 until minOf(originalLines.size, 4)).any { idx ->
                        val nextNorm = normalizeComparable(plainTexts[idx])
                        nextNorm.isNotEmpty() && nextNorm == p0Norm
                    }
                if (looksLikeSyncedIntroHeader && !repeatsImmediately) {
                    dropIndices.add(0)
                    if (originalLines.size >= 3 && p1IsArtist && (isUnsynced || t1 <= HEADER_PAIR_MAX_TIME_MS)) {
                        dropIndices.add(1)
                    }
                }
            }
        }

        // 2. Combined "Title - Artist", explicit credits, or known songwriter credits near the start.
        val headLimit = minOf(originalLines.size - 1, CREDIT_HEAD_SCAN_LIMIT)
        for (i in 0 until headLimit) {
            if (i in dropIndices) continue
            val plain = plainTexts[i]
            if (plain.isEmpty() || plain == "♫" || plain == "♪") continue
            val startMs = originalLines[i].startTimeMs.toLongOrNull() ?: 0L

            if (isExplicitCreditLine(plain) && (isUnsynced || startMs <= HEADER_TITLE_ARTIST_MAX_TIME_MS * 2)) {
                dropIndices.add(i)
                continue
            }

            if (normalizedCredits.isNotEmpty() &&
                (isUnsynced || startMs <= HEADER_TITLE_ARTIST_MAX_TIME_MS) &&
                matchesKnownCredit(plain, normalizedCredits)
            ) {
                dropIndices.add(i)
                continue
            }

            if (i < HEAD_SCAN_LIMIT &&
                (isUnsynced || startMs <= HEADER_TITLE_ARTIST_MAX_TIME_MS) &&
                titleVariants.isNotEmpty() &&
                primaryArtists.isNotEmpty() &&
                isTitleArtistHeaderLine(plain, titleVariants, primaryArtists)
            ) {
                dropIndices.add(i)
                continue
            }

            if (!isUnsynced &&
                i <= 1 &&
                startMs <= INTRO_CREDIT_MAX_TIME_MS &&
                looksLikeStandaloneIntroCredit(
                    plain = plain,
                    startMs = startMs,
                    originalLines = originalLines,
                    plainTexts = plainTexts,
                    lineIndex = i,
                    occurrenceCount = lineFrequency[normalizeComparable(plain)] ?: 1,
                )
            ) {
                dropIndices.add(i)
            }
        }

        // 3. Explicit technical credits in the trailing 2 lines (e.g. "Synced by X", "Source: Musixmatch").
        val tailStart = (originalLines.size - CREDIT_TAIL_SCAN_LIMIT).coerceAtLeast(headLimit)
        for (i in tailStart until originalLines.size) {
            if (isExplicitCreditLine(plainTexts[i])) {
                dropIndices.add(i)
            }
        }

        if (dropIndices.isEmpty() || dropIndices.size >= originalLines.size) {
            return lyrics
        }

        val cleanedLines =
            originalLines.filterIndexed { index, _ -> index !in dropIndices }
        return if (cleanedLines.isEmpty()) {
            lyrics
        } else {
            lyrics.copy(lines = cleanedLines)
        }
    }

    /**
     * Deterministically strips leading non-sung intro credit lines (such as `[00:07.22] 三 浦 徳 子`
     * in community rich-sync uploads) when a clean reference lyric sheet (e.g. LRCLIB, YouTube Music
     * official lyrics, or the same record's `syncedLyrics`/`plainLyric`) begins directly on a
     * subsequent line `k` (`1..3`) and the skipped leading lines do not appear in [reference].
     */
    fun stripLeadingNonSungLinesAgainstReference(
        candidate: Lyrics,
        reference: Lyrics?,
    ): Lyrics {
        val candLines = candidate.lines ?: return candidate
        val refLines = reference?.lines ?: return candidate
        if (candLines.size <= 2 || refLines.isEmpty()) return candidate

        val refNormalized =
            refLines
                .asSequence()
                .map { normalizeComparable(stripRichSyncTags(it.words)) }
                .filter { it.length >= 2 }
                .toList()
        if (refNormalized.isEmpty()) return candidate
        val refFirst = refNormalized.first()

        val candFirst = normalizeComparable(stripRichSyncTags(candLines[0].words))
        if (candFirst.length >= 2 && linesMatchClosely(candFirst, refFirst)) {
            return candidate
        }

        val refWholeText = refNormalized.joinToString("")

        val isUnsynced = candidate.syncType != "LINE_SYNCED" && candidate.syncType != "RICH_SYNCED"
        val maxProbe = minOf(REF_STRIP_MAX_LEADING_LINES, candLines.size - 1)

        var matchedAnchorIndex = -1
        for (k in 1..maxProbe) {
            val candNorm = normalizeComparable(stripRichSyncTags(candLines[k].words))
            if (candNorm.length < 3) continue
            if (linesMatchClosely(candNorm, refFirst)) {
                matchedAnchorIndex = k
                break
            }
        }
        if (matchedAnchorIndex <= 0) return candidate

        // Ensure every line before matchedAnchorIndex is genuinely an intro credit/metadata line
        // absent from reference — never strip real sung/spoken opening verses (e.g. "(You're wrong)"
        // or "When you first left me...") just because a reference sheet omitted an ad-lib or censored words.
        for (i in 0 until matchedAnchorIndex) {
            val startMs = candLines[i].startTimeMs.toLongOrNull() ?: 0L
            if (!isUnsynced && startMs > REF_STRIP_MAX_INTRO_TIME_MS) return candidate
            val plain = stripRichSyncTags(candLines[i].words)
            if (plain.isEmpty() || plain == "♫" || plain == "♪") continue
            if (!isPlausibleNonSungIntroMetadata(plain)) return candidate
            val norm = normalizeComparable(plain)
            if (norm.length >= 2 && norm in refWholeText) {
                return candidate
            }
        }

        return candidate.copy(lines = candLines.subList(matchedAnchorIndex, candLines.size))
    }

    private fun isPlausibleNonSungIntroMetadata(plain: String): Boolean {
        val trimmed = plain.trim()
        if (trimmed.isEmpty()) return true
        if (isExplicitCreditLine(trimmed)) return true
        if (isPureKanjiPersonalName(trimmed)) return true

        val normalized = normalizeFullwidth(trimmed)
        if ((normalized.startsWith("[") && normalized.endsWith("]")) ||
            (normalized.startsWith("(") && normalized.endsWith(")"))
        ) {
            val inner = normalized.substring(1, normalized.length - 1).trim().lowercase()
            return inner in NON_SUNG_SECTION_MARKERS || isExplicitCreditLine(inner)
        }

        val hasMetadataSeparator =
            TITLE_ARTIST_SEPARATORS.any { it in normalized } ||
                " | " in normalized ||
                ": " in normalized ||
                "：" in normalized
        return hasMetadataSeparator &&
            normalized.length <= 80 &&
            !normalized.contains('\'') &&
            !normalized.contains('’')
    }

    private fun isPureKanjiPersonalName(trimmed: String): Boolean {
        val noSpace = trimmed.filterNot { it.isWhitespace() }
        return noSpace.length in 2..5 &&
            noSpace.all { ch -> ch.code in 0x4E00..0x9FFF }
    }

    private fun linesMatchClosely(
        a: String,
        b: String,
    ): Boolean {
        if (a == b) return true
        if (a.length >= 4 && b.length >= 4 && (a in b || b in a)) return true
        val shorter = if (a.length <= b.length) a else b
        val longer = if (a.length <= b.length) b else a
        if (shorter.length < 4) return false
        var common = 0
        for (ch in shorter) {
            if (ch in longer) common++
        }
        return common.toFloat() / shorter.length.toFloat() >= 0.72f
    }

    /**
     * Strips isolated trailing punctuation (`,`, `;`, `.`, `、`, `，`, `；`, `。`) from translated
     * lyric lines while preserving expressive punctuation (`?`, `!`, `...`, `…`).
     */
    fun cleanTranslatedLinePunctuation(text: String): String {
        var result = text.trim()
        if (result.isEmpty()) return result
        while (result.isNotEmpty()) {
            val last = result.last()
            val shouldStrip =
                when (last) {
                    ',', ';', '、', '，', '；', '。' -> true
                    '.' -> !result.endsWith("..")
                    else -> false
                }
            if (!shouldStrip) break
            result = result.dropLast(1).trimEnd()
        }
        return result
    }

    fun cleanTranslatedLineRelativeToOriginal(
        translated: String,
        original: String?,
    ): String {
        var result = cleanTranslatedLinePunctuation(translated)
        if (result.isEmpty() || original.isNullOrBlank()) return result

        val cleanOrig = stripRichSyncTags(original).trim()
        if (cleanOrig.isEmpty()) return result

        // 1. Strip trailing ellipsis ("..." / "…") added by web sources when the original line has none.
        val origTrimmedEnd = cleanOrig.trimEnd('"', '”', '’', '\'', ')', ']', ' ')
        val origHasEllipsis = origTrimmedEnd.endsWith("..") || origTrimmedEnd.endsWith('…')
        if (!origHasEllipsis) {
            var stripped = result
            while (stripped.endsWith('…') || stripped.endsWith("..")) {
                stripped = stripped.trimEnd('.', '…').trimEnd()
            }
            if (stripped != result) {
                result = cleanTranslatedLinePunctuation(stripped)
            }
        }

        // 2. Strip stray unmatched trailing apostrophe (e.g. "...nos olhos'") when not in original.
        val origEndsWithApostrophe = cleanOrig.endsWith('\'') || cleanOrig.endsWith('’')
        if (!origEndsWithApostrophe && (result.endsWith('\'') || result.endsWith('’'))) {
            val quoteCount = result.count { it == '\'' || it == '’' }
            if (quoteCount % 2 == 1) {
                result = cleanTranslatedLinePunctuation(result.dropLast(1))
            }
        }

        // 3. Match leading uppercase when the original synced line begins with an uppercase letter.
        val origFirstLetter = cleanOrig.firstOrNull { it.isLetter() }
        if (origFirstLetter != null && origFirstLetter.isUpperCase()) {
            val firstLetterIdx = result.indexOfFirst { it.isLetter() }
            if (firstLetterIdx >= 0 && result[firstLetterIdx].isLowerCase()) {
                result =
                    buildString(result.length) {
                        append(result, 0, firstLetterIdx)
                        append(result[firstLetterIdx].uppercaseChar())
                        append(result, firstLetterIdx + 1, result.length)
                    }
            }
        }

        return result
    }

    fun sanitizeTranslatedLyrics(
        lyrics: Lyrics,
        originalLyrics: Lyrics? = null,
    ): Lyrics {
        val lines = lyrics.lines ?: return lyrics
        val origLines = originalLyrics?.lines
        val isSynced =
            origLines != null &&
                lyrics.syncType != "UNSYNCED" &&
                originalLyrics.syncType != "UNSYNCED"
        var changed = false
        val cleaned =
            lines.mapIndexed { idx, line ->
                val matchedOrig =
                    when {
                        origLines == null -> null
                        origLines.size == lines.size -> origLines[idx].words
                        isSynced -> {
                            val t = line.startTimeMs.toLongOrNull()
                            if (t != null) {
                                origLines
                                    .minByOrNull { kotlin.math.abs((it.startTimeMs.toLongOrNull() ?: 0L) - t) }
                                    ?.takeIf { kotlin.math.abs((it.startTimeMs.toLongOrNull() ?: 0L) - t) <= 1000L }
                                    ?.words
                            } else {
                                origLines.getOrNull(idx)?.words
                            }
                        }

                        else -> origLines.getOrNull(idx)?.words
                    }
                val updated = cleanTranslatedLineRelativeToOriginal(line.words, matchedOrig)
                if (updated != line.words) {
                    changed = true
                    line.copy(words = updated)
                } else {
                    line
                }
            }
        return if (changed) lyrics.copy(lines = cleaned) else lyrics
    }

    private fun isTitleArtistHeaderLine(
        plainLine: String,
        titleVariants: Set<String>,
        artists: Set<String>,
    ): Boolean {
        val normalizedLine = normalizeFullwidth(plainLine)
        for (sep in TITLE_ARTIST_SEPARATORS) {
            var searchFrom = 0
            while (searchFrom < normalizedLine.length) {
                val idx = normalizedLine.indexOf(sep, searchFrom)
                if (idx <= 0 || idx + sep.length >= normalizedLine.length) break
                val left = normalizedLine.substring(0, idx)
                val right = normalizedLine.substring(idx + sep.length)
                if ((matchesTitleVariants(left, titleVariants) && matchesAnyArtistText(right, artists)) ||
                    (matchesAnyArtistText(left, artists) && matchesTitleVariants(right, titleVariants))
                ) {
                    return true
                }
                searchFrom = idx + sep.length
            }
        }
        // Also handle compact "Title-Artist" / "Title - Artist" with irregular spacing.
        for (i in 1 until normalizedLine.length - 1) {
            val ch = normalizedLine[i]
            if (ch == '-' || ch == '–' || ch == '—') {
                val left = normalizedLine.substring(0, i)
                val right = normalizedLine.substring(i + 1)
                if ((matchesTitleVariants(left, titleVariants) && matchesAnyArtistText(right, artists)) ||
                    (matchesAnyArtistText(left, artists) && matchesTitleVariants(right, titleVariants))
                ) {
                    return true
                }
            }
        }
        // Handle "<Title> by <Artist>" header lines.
        val byIndex = normalizedLine.lowercase().indexOf(" by ")
        if (byIndex > 0 && byIndex + 4 < normalizedLine.length) {
            val left = normalizedLine.substring(0, byIndex)
            val right = normalizedLine.substring(byIndex + 4)
            if (matchesTitleVariants(left, titleVariants) && matchesAnyArtistText(right, artists)) {
                return true
            }
        }
        return false
    }

    private fun isExplicitCreditLine(plainLine: String): Boolean {
        val lower = plainLine.trim().lowercase()
        if (lower.isEmpty()) return false
        return EXPLICIT_CREDIT_PREFIXES.any { prefix -> lower.startsWith(prefix) }
    }

    private fun matchesKnownCredit(
        plainLine: String,
        normalizedCredits: Set<String>,
    ): Boolean {
        val whole = normalizeComparable(plainLine)
        if (whole.isNotEmpty() && whole in normalizedCredits) return true
        val parts = CREDIT_NAME_SPLIT_REGEX.split(normalizeFullwidth(plainLine))
        if (parts.size > 1) {
            val nonEmptyParts = parts.map(::normalizeComparable).filter { it.isNotEmpty() }
            if (nonEmptyParts.isNotEmpty() && nonEmptyParts.all { it in normalizedCredits }) {
                return true
            }
        }
        return false
    }

    private fun looksLikeStandaloneIntroCredit(
        plain: String,
        startMs: Long,
        originalLines: List<Line>,
        plainTexts: List<String>,
        lineIndex: Int,
        occurrenceCount: Int,
    ): Boolean {
        if (occurrenceCount > 1) return false
        val trimmed = plain.trim()
        if (trimmed.length !in 2..20) return false
        if (trimmed.any { it == '!' || it == '?' || it == '！' || it == '？' || it == ',' || it == '、' || it == '。' || it == '…' }) {
            return false
        }

        // Find the first actual vocal line after this intro credit.
        var nextVocalMs: Long? = null
        for (j in (lineIndex + 1) until originalLines.size) {
            val nextPlain = plainTexts[j]
            if (nextPlain.isEmpty() || nextPlain == "♫" || nextPlain == "♪") continue
            val ts = originalLines[j].startTimeMs.toLongOrNull() ?: continue
            nextVocalMs = ts
            break
        }
        val gapMs = (nextVocalMs ?: return false) - startMs
        if (gapMs < INTRO_CREDIT_MIN_VOCAL_GAP_MS) return false

        // Shape A: Pure CJK Kanji/Hanzi personal name (2..5 ideographs, zero kana/digits), e.g. `三浦徳子`.
        // Latin credit names are still caught reliably via explicit credit prefixes, Title-Artist pairs,
        // and track description credits (`extraCreditNames`) without risking false positives on sung phrases.
        return isPureKanjiPersonalName(trimmed)
    }

    private fun extractTitleVariants(rawTitle: String): Set<String> {
        if (rawTitle.isBlank()) return emptySet()
        val normalized = normalizeFullwidth(rawTitle)
        val stripped = stripNoiseSuffixes(normalized)
        val variants = LinkedHashSet<String>(4)
        normalizeComparable(stripped).takeIf { it.isNotEmpty() }?.let(variants::add)
        // Extract outside-parentheses and inside-parentheses variants (e.g. "少女A (Young Girl A)").
        val outside = PAREN_GROUP_REGEX.replace(stripped, " ").trim()
        normalizeComparable(outside).takeIf { it.isNotEmpty() }?.let(variants::add)
        PAREN_GROUP_REGEX.findAll(stripped).forEach { match ->
            val inside = stripNoiseSuffixes(match.groupValues[1])
            normalizeComparable(inside).takeIf { it.length >= 2 }?.let(variants::add)
        }
        return variants
    }

    private fun matchesTitleVariants(
        candidateText: String,
        expectedVariants: Set<String>,
    ): Boolean {
        if (expectedVariants.isEmpty() || candidateText.isBlank()) return false
        val candidateVariants = extractTitleVariants(candidateText)
        return candidateVariants.any { it in expectedVariants }
    }

    private fun matchesTitleOrTitleLyrics(
        candidateText: String,
        expectedVariants: Set<String>,
    ): Boolean {
        if (matchesTitleVariants(candidateText, expectedVariants)) return true
        val strippedSuffix = TITLE_LYRICS_SUFFIX_REGEX.replace(candidateText.trim(), "").trim()
        return strippedSuffix.isNotEmpty() &&
            strippedSuffix != candidateText.trim() &&
            matchesTitleVariants(strippedSuffix, expectedVariants)
    }

    private fun splitArtists(artistName: String): Set<String> {
        if (artistName.isBlank()) return emptySet()
        val normalized = normalizeFullwidth(artistName)
        val results = LinkedHashSet<String>(6)
        fun addToken(token: String) {
            val cleaned = stripNoiseSuffixes(token)
            normalizeComparable(cleaned).takeIf { it.isNotEmpty() }?.let(results::add)
            val outside = PAREN_GROUP_REGEX.replace(cleaned, " ").trim()
            normalizeComparable(outside).takeIf { it.isNotEmpty() }?.let(results::add)
            PAREN_GROUP_REGEX.findAll(cleaned).forEach { match ->
                normalizeComparable(stripNoiseSuffixes(match.groupValues[1]))
                    .takeIf { it.length >= 2 }
                    ?.let(results::add)
            }
        }
        addToken(normalized)
        ARTIST_SPLIT_CHARS_REGEX.split(normalized).forEach(::addToken)
        return results
    }

    private fun matchesAnyArtistText(
        candidateText: String,
        expectedArtists: Set<String>,
    ): Boolean {
        if (expectedArtists.isEmpty() || candidateText.isBlank()) return false
        val candidateParts = splitArtists(candidateText)
        return candidateParts.any { it in expectedArtists }
    }

    private fun normalizeFullwidth(text: String): String =
        buildString(text.length) {
            for (ch in text) {
                append(
                    when (ch) {
                        '（' -> '('
                        '）' -> ')'
                        '［' -> '['
                        '］' -> ']'
                        '／' -> '/'
                        '－' -> '-'
                        '：' -> ':'
                        '　' -> ' '
                        else -> ch
                    },
                )
            }
        }

    internal fun stripRichSyncTags(text: String): String =
        RICH_SYNC_TIME_TAG_REGEX
            .replace(text, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()

    private fun stripNoiseSuffixes(text: String): String =
        NOISE_SUFFIX_REGEX
            .replace(text, "")
            .replace(FEAT_TAIL_REGEX, "")
            .trim()

    internal fun normalizeComparable(text: String): String {
        if (text.isBlank()) return ""
        return buildString(text.length) {
            for (ch in text.lowercase()) {
                val folded = foldAccent(ch)
                if (folded.isLetterOrDigit()) {
                    append(folded)
                }
            }
        }
    }
}

private fun foldAccent(ch: Char): Char =
    when (ch) {
        'á', 'à', 'â', 'ã', 'ä', 'å', 'ă' -> 'a'
        'é', 'è', 'ê', 'ë' -> 'e'
        'í', 'ì', 'î', 'ï' -> 'i'
        'ó', 'ò', 'ô', 'õ', 'ö', 'ø' -> 'o'
        'ú', 'ù', 'û', 'ü' -> 'u'
        'ç' -> 'c'
        'ñ' -> 'n'
        'ş', 'ș' -> 's'
        'ţ', 'ț' -> 't'
        'ý', 'ÿ' -> 'y'
        else -> ch
    }
