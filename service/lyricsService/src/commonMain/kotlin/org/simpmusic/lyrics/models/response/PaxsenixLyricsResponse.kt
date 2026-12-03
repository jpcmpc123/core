package org.simpmusic.lyrics.models.response

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class PaxsenixLyricsResponse(
    val type: String? = null,
    val content: List<PaxsenixLyricsLine> = emptyList(),
    val elrc: String? = null,
    val elrcMultiPerson: String? = null,
    val ttmlContent: String? = null,
    val plain: String? = null,
)

@Serializable
data class PaxsenixLyricsLine(
    val timestamp: Long? = null,
    val endtime: Long? = null,
    val text: JsonElement? = null,
)

@Serializable
data class PaxsenixSyllable(
    val text: String = "",
    val part: Boolean? = null,
    val timestamp: Long? = null,
    val endtime: Long? = null,
)
