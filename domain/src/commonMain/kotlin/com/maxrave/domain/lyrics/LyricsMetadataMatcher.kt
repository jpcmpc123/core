package com.maxrave.domain.lyrics

import kotlin.math.abs

private val MATCHER_NOISE_PAREN_REGEX =
    Regex(
        """\s*[\(\[](?:official(?:\s+(?:music|lyric|lyrics|audio|visual|hd|4k|video))*\s*(?:video|audio|visualizer|mv)?|(?:music|lyric|lyrics)\s+video|lyrics?|audio|visualizer|mv|remaster(?:ed)?(?:\s+\d{4})?|\d{4}\s+remaster(?:ed)?|explicit|clean|hd|4k|radio\s+edit|single\s+edit|album\s+edit|clean\s+edit|explicit\s+edit|feat\.?[^\)\]]*|ft\.?[^\)\]]*|instrumental|off\s*vocal|karaoke(?:\s+version)?|ao\s+vivo|en\s+vivo|live)[\)\]]""",
        RegexOption.IGNORE_CASE,
    )
private val MATCHER_FEAT_TAIL_REGEX = Regex("""\s+(?:feat\.?|ft\.?|featuring)\s+.*$""", RegexOption.IGNORE_CASE)
private val MATCHER_TOPIC_REGEX = Regex("""\s*[-–—]\s*topic\s*$""", RegexOption.IGNORE_CASE)
private val MATCHER_MULTI_SPACE_REGEX = Regex("""\s+""")
private val ARTIST_SPLIT_REGEX = Regex("""(?:\s*[,&•/;]\s*|\s+(?:feat\.?|ft\.?|featuring|and|e|x)\s+)""", RegexOption.IGNORE_CASE)

private val EDITION_GROUP_REGEX = Regex("""[\(\[（［]([^\)\]）］]+)[\)\]）］]""")
private val EDITION_AFTER_DASH_REGEX = Regex("""\s[-–—]\s(.+)$""")

private val STANDARD_OFFICIAL_EDIT_REGEX =
    Regex("""\b(?:single\s+edit|album\s+edit|clean\s+edit|explicit\s+edit)\b""", RegexOption.IGNORE_CASE)
private val RADIO_EDIT_REGEX =
    Regex("""\bradio\s+edit\b""", RegexOption.IGNORE_CASE)

private val NO_LYRICS_SEGMENT_REGEX =
    Regex(
        """\b(?:instrumental|off\s*vocal|karaoke(?:\s+version)?|no\s*vocals?|vocaless|beat\s*only|backing\s*track|accompaniment|playback|pure\s*music|music\s*only|bgm|type\s+beat)\b|^\s*beat\s*$""",
        RegexOption.IGNORE_CASE,
    )
private val TYPE_BEAT_ANYWHERE_REGEX = Regex("""\btype\s+beat\b""", RegexOption.IGNORE_CASE)

private val EDITION_LIVE_REGEX =
    Regex("""\b(?:ao\s+vivo|en\s+vivo|live|concert|unplugged|ac[uú]stico\s+mtv|mtv\s+unplugged)\b|ライブ|コンサート""", RegexOption.IGNORE_CASE)
private val EDITION_ACOUSTIC_REGEX =
    Regex("""\b(?:ac[uú]stico|acoustic|stripped|piano\s+version)\b|アコースティック""", RegexOption.IGNORE_CASE)
private val EDITION_COVER_REGEX =
    Regex("""\b(?:cover|tribute)\b""", RegexOption.IGNORE_CASE)
private val EDITION_REMIX_REGEX =
    Regex("""\b(?:remix|mashup|rework|bootleg|club\s+mix|vip\s+mix|flip|dub|vip|edit)\b""", RegexOption.IGNORE_CASE)
private val EDITION_SPEED_REGEX =
    Regex("""\b(?:sped\s*up|slowed|reverb|nightcore|8d)\b""", RegexOption.IGNORE_CASE)
private val EDITION_EXTENDED_REGEX =
    Regex("""\b(?:extended|long\s+version|radio\s+edit|club\s+edit)\b""", RegexOption.IGNORE_CASE)
private val EDITION_STANDALONE_SUFFIX_REGEX =
    Regex("""(?:^|[\s\-–—])(?:ao\s+vivo|en\s+vivo|sped\s*up|slowed(?:\s*\+\s*reverb)?|nightcore|remix|mashup|bootleg|8d)\s*$""", RegexOption.IGNORE_CASE)

private val VARIANT_QUALIFIER_STOPWORDS =
    setOf(
        "remix",
        "rework",
        "bootleg",
        "mashup",
        "flip",
        "edit",
        "vip",
        "dub",
        "mix",
        "club",
        "version",
        "ver",
        "official",
        "audio",
        "video",
        "lyric",
        "lyrics",
        "slowed",
        "sped",
        "up",
        "reverb",
        "nightcore",
        "8d",
        "extended",
        "radio",
        "single",
        "album",
        "clean",
        "explicit",
        "the",
        "and",
        "feat",
        "ft",
        "by",
    )

enum class TrackEditionTag {
    LIVE,
    ACOUSTIC,
    REMIX,
    SPEED,
    EXTENDED,
    COVER,
}

enum class TrackVariantClass {
    STANDARD,
    NO_LYRICS_BY_NATURE,
    DERIVED_ALTERED,
    PERFORMANCE,
}

/**
 * Conservative track title, artist, edition, variant, and duration matching shared across lyrics
 * providers (LRCLIB, Spotify, BetterLyrics, SimpMusic, Paxsenix, Unison, NetEase, Letras) so an
 * instrumental, remix UGC, or live track never receives another artist's or studio cut's lyrics.
 */
object LyricsMetadataMatcher {
    const val DEFAULT_SYNCED_DURATION_TOLERANCE_SECONDS = 6

    /**
     * Classifies a track BEFORE any parenthetical/bracket sanitization.
     * Official `Radio Edit` / `Single Edit` / `Album Edit` / `Clean Edit` / `Explicit Edit` are
     * classified before `DERIVED_ALTERED`, and `edit`/`dub`/`flip`/`vip` require delimiter context.
     */
    fun classifyTrackVariant(
        title: String?,
        album: String? = null,
    ): TrackVariantClass {
        if (title.isNullOrBlank()) return TrackVariantClass.STANDARD
        val trimmed = title.trim()
        if (trimmed.equals("instrumental", ignoreCase = true) || TYPE_BEAT_ANYWHERE_REGEX.containsMatchIn(trimmed)) {
            return TrackVariantClass.NO_LYRICS_BY_NATURE
        }
        val delimitedSegments = extractDelimitedSegments(trimmed)
        if (delimitedSegments.any { NO_LYRICS_SEGMENT_REGEX.containsMatchIn(it) }) {
            return TrackVariantClass.NO_LYRICS_BY_NATURE
        }
        val editions = extractEditionTags(trimmed, album)
        if (TrackEditionTag.REMIX in editions || TrackEditionTag.SPEED in editions) {
            return TrackVariantClass.DERIVED_ALTERED
        }
        if (TrackEditionTag.LIVE in editions ||
            TrackEditionTag.ACOUSTIC in editions ||
            TrackEditionTag.EXTENDED in editions ||
            TrackEditionTag.COVER in editions
        ) {
            return TrackVariantClass.PERFORMANCE
        }
        return TrackVariantClass.STANDARD
    }

    /**
     * Extracts remixer/variant qualifiers from delimited remix segments (e.g. `"b3aky"` from
     * `"Change (B3AKY Remix)"` or `"chromatics"` from `"Blinding Lights (Chromatics Remix)"`).
     */
    fun extractVariantQualifiers(title: String?): Set<String> {
        if (title.isNullOrBlank()) return emptySet()
        val qualifiers = LinkedHashSet<String>(3)
        for (segment in extractDelimitedSegments(title)) {
            val cleanedForDerived = stripOfficialEditPhrases(segment)
            if (!EDITION_REMIX_REGEX.containsMatchIn(cleanedForDerived)) continue
            cleanedForDerived
                .lowercase()
                .split(Regex("""[^a-z0-9]+"""))
                .map(::normalizeAlnum)
                .filter { it.length >= 3 && it !in VARIANT_QUALIFIER_STOPWORDS }
                .forEach(qualifiers::add)
        }
        return qualifiers
    }

    fun extractEditionTags(
        title: String?,
        album: String? = null,
    ): Set<TrackEditionTag> {
        val tags = LinkedHashSet<TrackEditionTag>(2)
        fun scanDelimitedSegment(segment: String) {
            if (EDITION_LIVE_REGEX.containsMatchIn(segment)) tags.add(TrackEditionTag.LIVE)
            if (EDITION_ACOUSTIC_REGEX.containsMatchIn(segment)) tags.add(TrackEditionTag.ACOUSTIC)
            if (EDITION_COVER_REGEX.containsMatchIn(segment)) tags.add(TrackEditionTag.COVER)
            if (EDITION_EXTENDED_REGEX.containsMatchIn(segment)) tags.add(TrackEditionTag.EXTENDED)
            if (EDITION_SPEED_REGEX.containsMatchIn(segment)) tags.add(TrackEditionTag.SPEED)
            // Classify official Radio/Single/Album/Clean/Explicit Edit BEFORE generic `edit` remix detection.
            val withoutOfficialEdits = stripOfficialEditPhrases(segment)
            if (EDITION_REMIX_REGEX.containsMatchIn(withoutOfficialEdits)) {
                tags.add(TrackEditionTag.REMIX)
            }
        }
        if (!title.isNullOrBlank()) {
            EDITION_GROUP_REGEX.findAll(title).forEach { scanDelimitedSegment(it.groupValues[1]) }
            EDITION_AFTER_DASH_REGEX.find(title)?.let { scanDelimitedSegment(it.groupValues[1]) }
            EDITION_STANDALONE_SUFFIX_REGEX.find(title)?.let { match ->
                val value = match.value
                if (EDITION_LIVE_REGEX.containsMatchIn(value)) tags.add(TrackEditionTag.LIVE)
                if (EDITION_SPEED_REGEX.containsMatchIn(value)) tags.add(TrackEditionTag.SPEED)
                val withoutOfficialEdits = stripOfficialEditPhrases(value)
                if (Regex("""\b(?:remix|mashup|bootleg)\b""", RegexOption.IGNORE_CASE).containsMatchIn(withoutOfficialEdits)) {
                    tags.add(TrackEditionTag.REMIX)
                }
            }
        }
        if (!album.isNullOrBlank()) {
            if (EDITION_LIVE_REGEX.containsMatchIn(album)) tags.add(TrackEditionTag.LIVE)
            if (EDITION_ACOUSTIC_REGEX.containsMatchIn(album)) tags.add(TrackEditionTag.ACOUSTIC)
        }
        return tags
    }

    /**
     * Checks whether [candidateTitle] is compatible with [expectedTitle] for any text-search match
     * (synced or plain). Derived/altered variants (Remix, Mashup, Slowed, Nightcore, etc.) never
     * match an original/plain catalog entry or a blank candidate title.
     */
    fun editionsCompatibleForMatch(
        expectedTitle: String?,
        candidateTitle: String?,
        candidateAlbum: String? = null,
    ): Boolean {
        if (expectedTitle.isNullOrBlank()) return true
        val expectedVariant = classifyTrackVariant(expectedTitle, album = null)
        if (expectedVariant == TrackVariantClass.NO_LYRICS_BY_NATURE) return false
        if (candidateTitle.isNullOrBlank()) {
            return expectedVariant != TrackVariantClass.DERIVED_ALTERED
        }
        val expectedEditions = extractEditionTags(expectedTitle, album = null)
        val candidateEditions = extractEditionTags(candidateTitle, album = candidateAlbum)
        if (expectedVariant == TrackVariantClass.DERIVED_ALTERED) {
            val expectedDerived = expectedEditions.filter { it == TrackEditionTag.REMIX || it == TrackEditionTag.SPEED }.toSet()
            val candidateDerived = candidateEditions.filter { it == TrackEditionTag.REMIX || it == TrackEditionTag.SPEED }.toSet()
            if (expectedDerived != candidateDerived) return false
            val expectedQualifiers = extractVariantQualifiers(expectedTitle)
            if (expectedQualifiers.isNotEmpty()) {
                val candidateNorm = normalizeAlnum(candidateTitle)
                if (expectedQualifiers.none { it in candidateNorm }) return false
            }
            return true
        }
        val candidateVariant = classifyTrackVariant(candidateTitle, album = candidateAlbum)
        if (candidateVariant == TrackVariantClass.DERIVED_ALTERED || candidateVariant == TrackVariantClass.NO_LYRICS_BY_NATURE) {
            return false
        }
        return true
    }

    /**
     * Ensures synced lyrics come from a compatible recording edition (e.g. `(Ao Vivo)` does not
     * receive studio-timed LRC/TTML, and a studio track does not receive `Remix`/`Slowed`/`Live` LRC).
     *
     * When a live track's catalog entry omits the `(Ao Vivo)` / `(Live)` suffix from its title
     * (common on LRCLIB/Spotify albums like *Casa de Samba, Vol. 2*), allows sync ONLY if the
     * duration matches within `<= 2s` and the candidate has no conflicting edition tags.
     */
    fun editionsCompatibleForSync(
        expectedTitle: String?,
        candidateTitle: String?,
        candidateAlbum: String? = null,
        durationDiffSeconds: Int? = null,
    ): Boolean {
        if (expectedTitle.isNullOrBlank()) return true
        val expectedVariant = classifyTrackVariant(expectedTitle, album = null)
        if (expectedVariant == TrackVariantClass.NO_LYRICS_BY_NATURE) return false
        if (candidateTitle.isNullOrBlank()) {
            return expectedVariant == TrackVariantClass.STANDARD
        }
        if (!editionsCompatibleForMatch(expectedTitle, candidateTitle, candidateAlbum)) {
            return false
        }
        val expectedEditions = extractEditionTags(expectedTitle, album = null)
        val candidateEditions = extractEditionTags(candidateTitle, album = candidateAlbum)
        if (expectedEditions == candidateEditions) return true
        // Official Radio Edit may match a standard catalog entry when duration is strictly aligned.
        val radioEditOnly =
            expectedEditions == setOf(TrackEditionTag.EXTENDED) &&
                RADIO_EDIT_REGEX.containsMatchIn(expectedTitle) &&
                candidateEditions.isEmpty() &&
                (durationDiffSeconds == null || durationDiffSeconds <= DEFAULT_SYNCED_DURATION_TOLERANCE_SECONDS)
        if (radioEditOnly) return true
        val liveOnlyOmittedInCatalog =
            expectedEditions == setOf(TrackEditionTag.LIVE) &&
                candidateEditions.isEmpty() &&
                durationDiffSeconds != null &&
                durationDiffSeconds <= 2
        return liveOnlyOmittedInCatalog
    }

    fun titlesMatch(
        expectedTitle: String?,
        candidateTitle: String?,
    ): Boolean {
        if (expectedTitle.isNullOrBlank() || candidateTitle.isNullOrBlank()) return false
        if (!editionsCompatibleForMatch(expectedTitle, candidateTitle)) return false
        val expectedNorm = normalizeTitle(expectedTitle)
        val candidateNorm = normalizeTitle(candidateTitle)
        if (expectedNorm.isEmpty() || candidateNorm.isEmpty()) return false
        if (expectedNorm == candidateNorm) return true

        // Handle YouTube-style "Artist - Title" video titles vs clean catalog titles.
        val expectedAfterDash = extractAfterDash(expectedTitle)
        if (expectedAfterDash != null && normalizeTitle(expectedAfterDash) == candidateNorm) {
            return true
        }
        val candidateAfterDash = extractAfterDash(candidateTitle)
        if (candidateAfterDash != null && normalizeTitle(candidateAfterDash) == expectedNorm) {
            return true
        }
        return false
    }

    fun artistsMatch(
        expectedArtist: String?,
        candidateArtist: String?,
        expectedTitleHint: String? = null,
    ): Boolean {
        if (expectedArtist.isNullOrBlank() || candidateArtist.isNullOrBlank()) return false
        val allowTitleDashArtistHint =
            classifyTrackVariant(expectedTitleHint) != TrackVariantClass.DERIVED_ALTERED
        val expectedKeys = expandArtistKeys(expectedArtist, if (allowTitleDashArtistHint) expectedTitleHint else null)
        val candidateKeys = expandArtistKeys(candidateArtist, null)
        if (expectedKeys.isEmpty() || candidateKeys.isEmpty()) return false

        for (exp in expectedKeys) {
            for (cand in candidateKeys) {
                if (exp == cand) return true
                if (exp.length >= 4 && cand.length >= 4 && (exp in cand || cand in exp)) {
                    return true
                }
            }
        }
        return false
    }

    fun durationsMatch(
        expectedSeconds: Int?,
        candidateSeconds: Int?,
        toleranceSeconds: Int = DEFAULT_SYNCED_DURATION_TOLERANCE_SECONDS,
        rejectUnknownCandidateDuration: Boolean = false,
    ): Boolean {
        val exp = expectedSeconds?.takeIf { it > 0 } ?: return true
        val cand = candidateSeconds?.takeIf { it > 0 } ?: return !rejectUnknownCandidateDuration
        return abs(exp - cand) <= toleranceSeconds
    }

    private fun extractDelimitedSegments(raw: String): List<String> {
        val segments = ArrayList<String>(3)
        EDITION_GROUP_REGEX.findAll(raw).forEach { segments.add(it.groupValues[1]) }
        EDITION_AFTER_DASH_REGEX.find(raw)?.let { segments.add(it.groupValues[1]) }
        return segments
    }

    private fun stripOfficialEditPhrases(segment: String): String {
        var cleaned = STANDARD_OFFICIAL_EDIT_REGEX.replace(segment, " ")
        cleaned = RADIO_EDIT_REGEX.replace(cleaned, " ")
        return cleaned
    }

    private fun extractAfterDash(raw: String): String? {
        val seps = listOf(" - ", " – ", " — ")
        for (sep in seps) {
            val idx = raw.indexOf(sep)
            if (idx > 0 && idx + sep.length < raw.length) {
                return raw.substring(idx + sep.length)
            }
        }
        return null
    }

    private fun extractBeforeDash(raw: String): String? {
        val seps = listOf(" - ", " – ", " — ")
        for (sep in seps) {
            val idx = raw.indexOf(sep)
            if (idx > 0) {
                return raw.substring(0, idx)
            }
        }
        return null
    }

    private fun normalizeTitle(raw: String): String {
        var cleaned = raw.trim()
        repeat(2) {
            cleaned = MATCHER_NOISE_PAREN_REGEX.replace(cleaned, " ")
            cleaned = MATCHER_FEAT_TAIL_REGEX.replace(cleaned, "")
        }
        cleaned = MATCHER_MULTI_SPACE_REGEX.replace(cleaned, " ").trim()
        return normalizeAlnum(cleaned)
    }

    private fun expandArtistKeys(
        rawArtist: String,
        titleHint: String?,
    ): Set<String> {
        val keys = LinkedHashSet<String>(6)
        fun addArtistParts(source: String) {
            val noTopic = MATCHER_TOPIC_REGEX.replace(source.trim(), "").trim()
            val noFeat = MATCHER_FEAT_TAIL_REGEX.replace(noTopic, "").trim()
            val full = normalizeAlnum(noFeat)
            if (full.isNotEmpty()) keys.add(full)
            ARTIST_SPLIT_REGEX.split(noTopic).forEach { part ->
                val norm = normalizeAlnum(part)
                if (norm.isNotEmpty()) keys.add(norm)
            }
        }
        addArtistParts(rawArtist)
        if (!titleHint.isNullOrBlank()) {
            extractBeforeDash(titleHint)?.let(::addArtistParts)
        }
        return keys
    }

    internal fun normalizeAlnum(raw: String): String {
        if (raw.isBlank()) return ""
        return buildString(raw.length) {
            for (ch in raw.lowercase()) {
                val folded = foldMetadataAccent(ch)
                if (folded.isLetterOrDigit()) {
                    append(folded)
                }
            }
        }
    }
}

private fun foldMetadataAccent(ch: Char): Char =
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
