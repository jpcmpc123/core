package com.maxrave.domain.lyrics

import com.maxrave.domain.data.model.metadata.Lyrics

private val RICH_TAG_STRIP_REGEX = Regex("""<\d{1,3}:\d{2}(?:[.:]\d{1,3})?>""")
private val MULTI_SPACE_REGEX = Regex("""\s+""")
private val NON_WORD_SPLIT_REGEX = Regex("""[\s,.;:!?'"()\[\]{}/\\|<>@#$%^&*_+=~`-]+""")

private val BRACKETED_TOKEN_REGEX = Regex("""[\(\[]\s*([^\)\]]+?)\s*[\)\]]""")

private val EXPLICIT_INSTRUMENTAL_TITLE_TAG_REGEX =
    Regex(
        """[\(\[]\s*(?:instrumental|off\s*vocal|karaoke(?:\s+version)?|no\s*vocals?|vocaless|beat(?:\s+only)?|accompaniment|playback|pure\s*music|music\s*only|bgm|backing\s*track|(?:piano|guitar|violin|cello|acoustic)\s+solo|(?:original|instrumental)\s+score)\s*[\)\]]""",
        RegexOption.IGNORE_CASE,
    )
private val TRAILING_INSTRUMENTAL_DASH_REGEX =
    Regex(
        """\s*[-–—]\s*(?:instrumental|off\s*vocal|karaoke(?:\s+version)?|no\s*vocals?|beat(?:\s+only)?|backing\s*track|pure\s*music|bgm|(?:piano|guitar|violin|cello)\s+solo)\s*$""",
        RegexOption.IGNORE_CASE,
    )
private val TYPE_BEAT_REGEX = Regex("""\btype\s+beat\b""", RegexOption.IGNORE_CASE)

private val ASR_SOUND_CUE_KEYWORDS =
    setOf(
        "music",
        "musica",
        "muzica",
        "musique",
        "musik",
        "muziek",
        "muzyka",
        "musiikki",
        "музыка",
        "音楽",
        "음악",
        "音乐",
        "संगीत",
        "applause",
        "aplausos",
        "applausi",
        "applaudissements",
        "aplauze",
        "laughter",
        "risos",
        "risadas",
        "rires",
        "lachen",
        "risas",
        "cheering",
        "cheers",
        "singing",
        "canto",
        "cantando",
        "vocalizing",
        "humming",
        "foreign",
        "noise",
        "noisy",
        "silence",
        "silencio",
        "ambient",
        "sound",
        "audio",
        "groan",
        "sigh",
    )

private val INSTRUMENTAL_MARKER_KEYWORDS =
    setOf(
        "instrumental",
        "intro",
        "outro",
        "interlude",
        "interludio",
        "solo",
        "break",
        "pausa",
        "pausa instrumental",
        "music",
        "musica",
        "pure music",
        "musica pura",
        "music only",
        "somente instrumental",
        "apenas instrumental",
        "no lyrics",
        "sem letra",
        "sin letra",
    )

private val INSTRUMENTAL_PLACEHOLDER_EXACT =
    setOf(
        "纯音乐",
        "純音樂",
        "纯音乐请欣赏",
        "純音樂請欣賞",
        "此歌曲为没有填词的纯音乐请您欣赏",
        "此歌曲为没有填词的纯音乐",
        "没有填词",
        "沒有填詞",
        "无歌词",
        "無歌詞",
        "暂无歌词",
        "暫無歌詞",
        "该歌曲暂无歌词",
        "此曲无词",
        "纯伴奏",
        "純伴奏",
        "请欣赏",
        "請欣賞",
        "敬请欣赏",
        "敬請欣賞",
        "instrumental",
        "instrumental only",
        "pure music",
        "pure music enjoy",
        "enjoy the music",
        "music only",
        "no lyrics",
        "no lyrics available",
        "lyrics unavailable",
        "lyrics not available",
        "this is an instrumental",
        "musica instrumental",
        "apenas instrumental",
        "somente instrumental",
        "musica pura",
        "musica pura aproveite",
        "aproveite a musica",
        "aproveite a música",
        "sem letra",
        "letra indisponivel",
        "sin letra",
        "solo musica",
        "sans paroles",
        "インストゥルメンタル",
        "歌詞なし",
        "연주곡",
        "가사 없음",
    )

private val INSTRUMENTAL_PLACEHOLDER_SUBSTRINGS =
    listOf(
        "纯音乐",
        "純音樂",
        "没有填词",
        "沒有填詞",
        "此歌曲为没有填词",
        "无歌词",
        "無歌詞",
        "暂无歌词",
        "暫無歌詞",
        "此曲无词",
        "纯伴奏",
        "純伴奏",
        "pure music",
        "instrumental only",
        "this is an instrumental",
        "musica pura aproveite",
        "música pura aproveite",
        "no lyrics available",
        "lyrics not available",
    )

private const val MAX_ASR_CUE_RATIO = 0.15f
private const val MIN_REAL_LINES_WITH_ASR_CUES = 3
private const val MIN_AVG_WORDS_WITH_ASR_CUES = 3.2f
private const val MAX_SHORT_LINE_RATIO_WITH_ASR_CUES = 0.55f
private const val SHORT_TAIL_TRUNCATION_LINE_RATIO = 0.78f
private const val SEVERE_TRUNCATION_LINE_RATIO = 0.60f
private const val POSSIBLY_TRUNCATED_DURATION_RATIO = 0.72

private val VALID_SINGLE_LETTER_WORDS = setOf("a", "e", "i", "o", "u", "y", "é", "à", "ó")

/**
 * Detects unambiguous non-vocal / instrumental track titles so the app does not attach
 * another artist's lyrics to beats, karaoke, or instrumental releases.
 */
object LyricsInstrumentalDetector {
    fun isExplicitlyInstrumentalTitle(title: String?): Boolean {
        if (title.isNullOrBlank()) return false
        val trimmed = title.trim()
        if (trimmed.equals("instrumental", ignoreCase = true)) return true
        if (EXPLICIT_INSTRUMENTAL_TITLE_TAG_REGEX.containsMatchIn(trimmed)) return true
        if (TRAILING_INSTRUMENTAL_DASH_REGEX.containsMatchIn(trimmed)) return true
        if (TYPE_BEAT_REGEX.containsMatchIn(trimmed)) return true
        return false
    }
}

/**
 * Guards lyrics quality against corrupted YouTube automatic speech recognition (ASR) captions
 * (both tagged `[Muzică]`/`[Music]`/`[Applause]` and tagless garbled fragments like `.`, `soha`,
 * `am`, `me f`, `de`) and instrumental-only placeholders.
 */
object LyricsContentQualityGuard {
    fun isAsrSoundCueLine(rawLine: String): Boolean =
        matchesCueOnlyLine(rawLine, ASR_SOUND_CUE_KEYWORDS)

    fun isInstrumentalPlaceholderText(rawText: String?): Boolean {
        if (rawText.isNullOrBlank()) return false
        val nonBlankLines = rawText.lines().map { stripRichTags(it) }.filter { it.isNotEmpty() }
        if (nonBlankLines.isEmpty()) return false
        if (nonBlankLines.size <= 4 && nonBlankLines.all { isInstrumentalOnlyMarkerLine(it) }) {
            return true
        }
        val foldedWhole = foldCueText(nonBlankLines.joinToString(" "))
        if (foldedWhole in INSTRUMENTAL_PLACEHOLDER_EXACT) return true
        if (nonBlankLines.size <= 3 &&
            foldedWhole.length <= 64 &&
            INSTRUMENTAL_PLACEHOLDER_SUBSTRINGS.any { foldedWhole.contains(it) }
        ) {
            return true
        }
        return false
    }

    fun isInstrumentalOnlyLyrics(lyrics: Lyrics?): Boolean {
        val lines = lyrics?.lines ?: return false
        if (lines.isEmpty()) return false
        var markerCount = 0
        val nonMarkerLines = ArrayList<String>(lines.size)
        for (line in lines) {
            val plain = stripRichTags(line.words)
            if (plain.isEmpty()) continue
            if (isInstrumentalOnlyMarkerLine(plain)) {
                markerCount++
            } else {
                nonMarkerLines.add(plain)
            }
        }
        if (nonMarkerLines.isEmpty()) return markerCount > 0
        if (nonMarkerLines.size <= 3 && isInstrumentalPlaceholderText(nonMarkerLines.joinToString("\n"))) {
            return true
        }
        return false
    }

    fun isInstrumentalOnlyMarkerLine(rawLine: String): Boolean {
        val plain = stripRichTags(rawLine)
        if (plain.isEmpty()) return false
        val withoutEmoji = plain.replace("🎶", "").replace("🎵", "")
        if (withoutEmoji.all { it == '♫' || it == '♪' || it == '•' || it == '·' || it == '-' || it.isWhitespace() }) {
            return true
        }
        if (matchesCueOnlyLine(rawLine, INSTRUMENTAL_MARKER_KEYWORDS)) {
            return true
        }
        val folded = foldCueText(plain)
        if (folded.isEmpty()) return false
        if (folded in INSTRUMENTAL_PLACEHOLDER_EXACT) return true
        if (folded.length <= 48 && INSTRUMENTAL_PLACEHOLDER_SUBSTRINGS.any { folded.contains(it) }) {
            return true
        }
        return false
    }

    /**
     * Returns `true` when [lyrics] looks like genuine sung lyrics rather than empty markers,
     * pure instrumental cues, or broken ASR captions (with or without `[Muzică]`/`[Music]` tags).
     */
    fun isAcceptableContent(lyrics: Lyrics?): Boolean {
        val lines = lyrics?.lines ?: return false
        if (lyrics.error || lines.isEmpty()) return false
        if (isInstrumentalOnlyLyrics(lyrics)) return false

        var asrCueCount = 0
        var instrumentalMarkerCount = 0
        var punctuationOnlyCount = 0
        val realLines = ArrayList<String>(lines.size)

        for (line in lines) {
            val plain = stripRichTags(line.words)
            if (plain.isEmpty()) continue
            when {
                isAsrSoundCueLine(plain) -> asrCueCount++
                isInstrumentalOnlyMarkerLine(plain) -> instrumentalMarkerCount++
                hasReadableChar(plain) -> realLines.add(plain)
                else -> punctuationOnlyCount++
            }
        }

        if (realLines.isEmpty()) return false
        if (realLines.size <= 3 && isInstrumentalPlaceholderText(realLines.joinToString("\n"))) {
            return false
        }

        val wordCounts = realLines.map(::effectiveWordCount)
        val avgWords = wordCounts.sum().toFloat() / realLines.size.toFloat()
        val shortLineRatio = wordCounts.count { it <= 2 }.toFloat() / realLines.size.toFloat()

        // Rule A: Any ASR sound cue present (`[Muzică]`, `[Music]`, `[Applause]`, etc.).
        if (asrCueCount > 0) {
            val nonBlankCount = asrCueCount + instrumentalMarkerCount + punctuationOnlyCount + realLines.size
            if (asrCueCount >= 2 && asrCueCount.toFloat() / nonBlankCount.toFloat() >= MAX_ASR_CUE_RATIO) {
                return false
            }
            if (realLines.size < MIN_REAL_LINES_WITH_ASR_CUES) {
                return false
            }
            if (avgWords < MIN_AVG_WORDS_WITH_ASR_CUES) {
                return false
            }
            if (shortLineRatio >= MAX_SHORT_LINE_RATIO_WITH_ASR_CUES) {
                return false
            }
        }

        // Rule B: Tagless garbled/phonetic ASR (e.g. ".", "min tamb passa", "soha", "am", "me f", "de").
        // Guarded by uniqueRatio and non-CJK check so repetitive real choruses and CJK songs are never rejected.
        val cjkLineCount = realLines.count(::isCjkLine)
        val isCjkDominant = cjkLineCount.toFloat() / realLines.size.toFloat() >= 0.40f
        if (!isCjkDominant && realLines.size >= 5) {
            val uniqueCount = realLines.map { it.lowercase() }.distinct().size
            val uniqueRatio = uniqueCount.toFloat() / realLines.size.toFloat()
            val tinyOrFragmentCount = realLines.count(::isTinyOrFragmentLine)
            val tinyOrFragmentRatio = tinyOrFragmentCount.toFloat() / realLines.size.toFloat()
            val totalContentLines = realLines.size + punctuationOnlyCount
            val junkLineRatio = (punctuationOnlyCount + tinyOrFragmentCount).toFloat() / totalContentLines.toFloat()

            if (avgWords <= 2.3f && shortLineRatio >= 0.65f && tinyOrFragmentRatio >= 0.25f && uniqueRatio >= 0.55f) {
                return false
            }
            if (tinyOrFragmentRatio >= 0.45f && avgWords <= 2.6f && uniqueRatio >= 0.50f) {
                return false
            }
            if (junkLineRatio >= 0.45f && avgWords <= 2.5f && uniqueRatio >= 0.50f) {
                return false
            }
        }

        return true
    }

    fun countSubstantiveLines(lyrics: Lyrics?): Int {
        val lines = lyrics?.lines ?: return 0
        var count = 0
        for (line in lines) {
            val plain = stripRichTags(line.words)
            if (plain.isEmpty()) continue
            if (isAsrSoundCueLine(plain) || isInstrumentalOnlyMarkerLine(plain)) continue
            if (hasReadableChar(plain)) count++
        }
        return count
    }

    /**
     * Returns `true` when [candidate] appears cut short compared to a verified [reference]
     * sheet of the same song (e.g., an LRC that stops after verse 1 while the full sheet continues).
     */
    fun isSignificantlyTruncatedAgainstReference(
        candidate: Lyrics?,
        reference: Lyrics?,
    ): Boolean {
        val candidateLines = extractNormalizedSubstantiveLines(candidate)
        val referenceLines = extractNormalizedSubstantiveLines(reference)
        if (referenceLines.size < 8 || candidateLines.isEmpty()) return false
        if (candidateLines.size >= referenceLines.size) return false

        val lineRatio = candidateLines.size.toFloat() / referenceLines.size.toFloat()
        if (lineRatio >= SHORT_TAIL_TRUNCATION_LINE_RATIO) return false

        // Ensure both actually represent the same song before flagging truncation.
        val candidateSet = candidateLines.toHashSet()
        val openingOverlap =
            referenceLines.take(minOf(6, referenceLines.size)).any { it in candidateSet } ||
                candidateLines.take(minOf(6, candidateLines.size)).any { it in referenceLines }
        if (!openingOverlap) return false

        if (referenceLines.size >= 10 && lineRatio < SEVERE_TRUNCATION_LINE_RATIO) {
            return true
        }

        val referenceTailWindowStart = (referenceLines.size * 0.75).toInt().coerceAtLeast(1)
        val referenceTailCandidates =
            referenceLines
                .subList(referenceTailWindowStart, referenceLines.size)
                .filter { it.length >= 6 }
                .distinct()
                .takeLast(3)
        if (referenceTailCandidates.isEmpty()) return false

        val candidateTailWindowStart = (candidateLines.size * 0.65).toInt()
        val candidateTail =
            candidateLines.subList(candidateTailWindowStart, candidateLines.size).toHashSet()
        val tailMatched = referenceTailCandidates.any { it in candidateTail }
        return !tailMatched
    }

    /**
     * Soft truncation signal: synced sung lines finish noticeably earlier than the track's known
     * duration (< 72% on tracks >= 90s). Unlike [hasInvalidOrMismatchedSyncedTiming], this does not
     * hard-reject songs with long instrumental outros on its own, but warns the resolver not to
     * stop scanning other providers early.
     */
    fun isSyncedEndingPossiblyTruncated(
        lyrics: Lyrics?,
        durationSeconds: Int?,
    ): Boolean {
        val validDuration = durationSeconds?.takeIf { it >= 90 } ?: return false
        val lines = lyrics?.lines ?: return false
        if (lyrics.syncType != "LINE_SYNCED" && lyrics.syncType != "RICH_SYNCED") return false
        var maxSungMs = 0L
        var sungLineCount = 0
        for (line in lines) {
            val plain = stripRichTags(line.words)
            if (plain.isEmpty() || isInstrumentalOnlyMarkerLine(plain) || isAsrSoundCueLine(plain)) continue
            val ts = line.startTimeMs.toLongOrNull() ?: continue
            if (hasReadableChar(plain)) {
                sungLineCount++
                if (ts > maxSungMs) maxSungMs = ts
            }
        }
        if (sungLineCount < 3 || maxSungMs <= 0L) return false
        return maxSungMs < (validDuration * 1_000L * POSSIBLY_TRUNCATED_DURATION_RATIO).toLong()
    }

    /**
     * Strips isolated YouTube closed-caption audio cue lines (like `[Music]` at 00:02) from
     * otherwise acceptable human-subtitled lyrics so they do not clutter playback.
     */
    fun stripAsrSoundCueLines(lyrics: Lyrics): Lyrics {
        val lines = lyrics.lines ?: return lyrics
        if (lines.size <= 1) return lyrics
        var removedAny = false
        val filtered =
            lines.filter { line ->
                val drop = isAsrSoundCueLine(line.words)
                if (drop) removedAny = true
                !drop
            }
        if (!removedAny || filtered.isEmpty()) return lyrics
        return lyrics.copy(lines = filtered)
    }

    /**
     * Detects clearly broken or wrong-cut synced timing:
     * - all sung lines collapsed at <= 0ms;
     * - severe overshoot (> trackDuration + 8s);
     * - severe truncation (< 35% of track duration on tracks >= 90s when lines >= 5);
     * - multiple severe non-monotonic backward jumps (> 5s).
     */
    fun hasInvalidOrMismatchedSyncedTiming(
        lyrics: Lyrics?,
        durationSeconds: Int?,
    ): Boolean {
        val lines = lyrics?.lines ?: return false
        if (lyrics.syncType != "LINE_SYNCED" && lyrics.syncType != "RICH_SYNCED") return false
        if (lines.isEmpty()) return false

        var prevTs = -1L
        var severeBackwardJumps = 0
        var maxSungMs = 0L
        var sungLineCount = 0

        for (line in lines) {
            val plain = stripRichTags(line.words)
            val ts = line.startTimeMs.toLongOrNull() ?: continue
            if (plain.isNotEmpty() && plain != "♫" && plain != "♪") {
                sungLineCount++
                if (ts > maxSungMs) maxSungMs = ts
                if (prevTs >= 0L && ts + 5_000L < prevTs) {
                    severeBackwardJumps++
                }
                prevTs = ts
            }
        }
        if (sungLineCount >= 2 && maxSungMs <= 0L) return true
        if (severeBackwardJumps > 2) return true

        val validDuration = durationSeconds?.takeIf { it > 0 } ?: return false
        val durationMs = validDuration * 1_000L
        if (maxSungMs > durationMs + 7_000L) return true
        if (validDuration >= 90 && sungLineCount >= 5) {
            if (maxSungMs < (durationMs * 0.45).toLong()) {
                return true
            }
            if (sungLineCount < 25 && maxSungMs < (durationMs * 0.58).toLong()) {
                return true
            }
        }
        return false
    }

    private fun extractNormalizedSubstantiveLines(lyrics: Lyrics?): List<String> {
        val lines = lyrics?.lines ?: return emptyList()
        return lines.mapNotNull { line ->
            val plain = stripRichTags(line.words)
            if (plain.isEmpty() || isAsrSoundCueLine(plain) || isInstrumentalOnlyMarkerLine(plain) || !hasReadableChar(plain)) {
                null
            } else {
                foldCueText(plain).takeIf { it.isNotEmpty() }
            }
        }
    }

    private fun isTinyOrFragmentLine(plainLine: String): Boolean {
        val tokens = NON_WORD_SPLIT_REGEX.split(plainLine).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return true
        val letterCount = plainLine.count { it.isLetterOrDigit() }
        if (letterCount <= 3) return true
        // Truncated phonetic fragment containing a dangling single consonant (e.g. "me f", "t b").
        if (tokens.size <= 3 && tokens.any { it.length == 1 && it.lowercase() !in VALID_SINGLE_LETTER_WORDS }) {
            return true
        }
        return false
    }

    private fun isCjkLine(plainLine: String): Boolean =
        plainLine.count { ch ->
            val code = ch.code
            code in 0x3040..0x30FF ||
                code in 0x4E00..0x9FFF ||
                code in 0xAC00..0xD7AF
        } >= 2

    private fun matchesCueOnlyLine(
        rawLine: String,
        keywords: Set<String>,
    ): Boolean {
        val plain = stripRichTags(rawLine)
        if (plain.isEmpty()) return false
        val matches = BRACKETED_TOKEN_REGEX.findAll(plain).toList()
        if (matches.isEmpty()) return false
        val remainder = BRACKETED_TOKEN_REGEX.replace(plain, "").trim()
        if (remainder.any { it.isLetterOrDigit() }) return false
        return matches.all { match ->
            val inner = foldCueText(match.groupValues[1])
            inner.isNotEmpty() &&
                (inner in keywords || inner.split(' ').all { token -> token in keywords })
        }
    }

    private fun foldCueText(raw: String): String =
        buildString(raw.length) {
            var prevSpace = true
            for (ch in raw.replace("🎶", "").replace("🎵", "").lowercase()) {
                val folded = foldAccent(ch)
                when {
                    folded.isLetterOrDigit() -> {
                        append(folded)
                        prevSpace = false
                    }
                    folded == '♫' || folded == '♪' -> Unit
                    !prevSpace -> {
                        append(' ')
                        prevSpace = true
                    }
                }
            }
        }.trim()

    private fun stripRichTags(text: String): String =
        RICH_TAG_STRIP_REGEX
            .replace(text, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()

    private fun hasReadableChar(text: String): Boolean =
        text.any { it.isLetterOrDigit() }

    private fun effectiveWordCount(plainLine: String): Int {
        val spaceWords = NON_WORD_SPLIT_REGEX.split(plainLine).count { it.isNotEmpty() }
        // CJK/Japanese/Korean lines rarely use spaces; prevent false fragmentation flags.
        val cjkChars =
            plainLine.count { ch ->
                val code = ch.code
                code in 0x3040..0x30FF || // Hiragana & Katakana
                    code in 0x4E00..0x9FFF || // CJK Unified Ideographs
                    code in 0xAC00..0xD7AF // Hangul Syllables
            }
        return if (cjkChars >= 4) maxOf(spaceWords, cjkChars / 2) else spaceWords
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
