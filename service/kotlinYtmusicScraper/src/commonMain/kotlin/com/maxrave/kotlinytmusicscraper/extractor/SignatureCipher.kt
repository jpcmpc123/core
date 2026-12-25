package com.maxrave.kotlinytmusicscraper.extractor

import com.maxrave.kotlinytmusicscraper.models.response.PlayerResponse
import io.ktor.http.URLBuilder
import io.ktor.http.parseQueryString

data class DecodedCipherBatch(
    val signatures: Map<String, String>,
    val nParameters: Map<String, String>,
)

/**
 * The pieces of one format's `signatureCipher` — the obfuscated signature, the query parameter
 * it must travel under once solved, the plain stream URL it belongs to, and that URL's own
 * throttling parameter (`n`), which has to be solved separately.
 *
 * A cipher is a query string of its own (`s=…&sp=sig&url=…`), so the parsing is the same one
 * `YouTube.getNParam` already does when it only needs the `n` out of a response.
 */
internal class SignatureCipherParts(
    val signature: String,
    val signatureParameter: String,
    val baseUrl: String,
    val nParameter: String?,
)

/**
 * Split a raw `signatureCipher` into its [SignatureCipherParts], or null when it does not parse
 * — a cipher without a signature or without its URL can never be turned into a stream URL, and
 * the caller treats that as "this candidate cannot be solved here".
 */
internal fun parseSignatureCipher(cipher: String): SignatureCipherParts? {
    val params = parseQueryString(cipher)
    val signature = params["s"] ?: return null
    val baseUrl = params["url"] ?: return null
    val nParameter =
        runCatching { URLBuilder(baseUrl).parameters["n"] }.getOrNull()
    return SignatureCipherParts(
        signature = signature,
        signatureParameter = params["sp"] ?: "sig",
        baseUrl = baseUrl,
        nParameter = nParameter,
    )
}

/**
 * The playable URL for a cipher whose challenges were solved: the base URL carrying the solved
 * signature under its own parameter name and, when the URL had one, the solved `n` in place of
 * the obfuscated one. Assembled the way `NewPipeUtils.getStreamUrl` assembles it for the old
 * PipePipe manager — `URLBuilder` encodes the values, so a signature is never spliced in raw.
 */
internal fun SignatureCipherParts.assembleUrl(
    decodedSignature: String,
    decodedNParameter: String?,
): String {
    val builder = URLBuilder(baseUrl)
    builder.parameters[signatureParameter] = decodedSignature
    if (decodedNParameter != null) {
        builder.parameters["n"] = decodedNParameter
    }
    return builder.toString()
}

internal fun extractNParameter(url: String): String? =
    runCatching { URLBuilder(url).parameters["n"] }.getOrNull()?.takeIf { it.isNotBlank() }

internal fun replaceNParameter(
    url: String,
    decodedNParameter: String,
): String {
    val builder = URLBuilder(url)
    builder.parameters["n"] = decodedNParameter
    return builder.toString()
}

internal fun applyDecodedCiphersToFormats(
    formats: List<PlayerResponse.StreamingData.Format>,
    decode: (signatures: List<String>, nParams: List<String>) -> DecodedCipherBatch?,
): List<PlayerResponse.StreamingData.Format>? {
    val parsedByIndex =
        formats.mapIndexedNotNull { index, format ->
            if (!format.isAudio || !format.url.isNullOrEmpty()) return@mapIndexedNotNull null
            val cipher = format.signatureCipher?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
            val parts = parseSignatureCipher(cipher) ?: return@mapIndexedNotNull null
            index to parts
        }
    val directNByIndex =
        formats.mapIndexedNotNull { index, format ->
            if (!format.isAudio) return@mapIndexedNotNull null
            val directUrl = format.url?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
            val nParam = extractNParameter(directUrl) ?: return@mapIndexedNotNull null
            index to nParam
        }
    if (parsedByIndex.isEmpty() && directNByIndex.isEmpty()) return null

    val signatures = parsedByIndex.map { it.second.signature }.distinct()
    val nParameters = (parsedByIndex.mapNotNull { it.second.nParameter } + directNByIndex.map { it.second }).distinct()
    val batch = decode(signatures, nParameters) ?: return null

    val partsMap = parsedByIndex.toMap()
    val directNMap = directNByIndex.toMap()
    var solvedAny = false
    val updated =
        formats.mapIndexed { index, format ->
            val parts = partsMap[index]
            if (parts != null) {
                val solvedSig = batch.signatures[parts.signature] ?: return@mapIndexed format
                val solvedN =
                    if (parts.nParameter != null) {
                        batch.nParameters[parts.nParameter] ?: return@mapIndexed format
                    } else {
                        null
                    }
                val assembled = parts.assembleUrl(solvedSig, solvedN)
                solvedAny = true
                return@mapIndexed format.copy(
                    url = assembled,
                    contentLength = contentLengthOf(assembled) ?: format.contentLength,
                )
            }
            val directN = directNMap[index] ?: return@mapIndexed format
            val solvedN = batch.nParameters[directN] ?: return@mapIndexed format
            if (solvedN == directN) return@mapIndexed format
            val directUrl = format.url ?: return@mapIndexed format
            val rewritten = replaceNParameter(directUrl, solvedN)
            solvedAny = true
            format.copy(
                url = rewritten,
                contentLength = contentLengthOf(rewritten) ?: format.contentLength,
            )
        }
    return updated.takeIf { solvedAny }
}

internal fun decodeFormatWithBatch(
    format: PlayerResponse.StreamingData.Format,
    parsedByKey: Map<String, SignatureCipherParts>,
    batch: DecodedCipherBatch,
): PlayerResponse.StreamingData.Format? {
    if (!format.isAudio) return null
    val directUrl = format.url?.takeIf { it.isNotBlank() }
    if (directUrl != null) {
        val rawN = extractNParameter(directUrl) ?: return null
        val solvedN = batch.nParameters[rawN] ?: return null
        if (solvedN == rawN) return null
        val rewritten = replaceNParameter(directUrl, solvedN)
        return format.copy(
            url = rewritten,
            contentLength = contentLengthOf(rewritten) ?: format.contentLength,
        )
    }
    val cipher = format.signatureCipher ?: return null
    val parts = parsedByKey[cipher] ?: return null
    val solvedSig = batch.signatures[parts.signature] ?: return null
    val solvedN =
        if (parts.nParameter != null) {
            batch.nParameters[parts.nParameter] ?: return null
        } else {
            null
        }
    val assembled = parts.assembleUrl(solvedSig, solvedN)
    return format.copy(
        url = assembled,
        contentLength = contentLengthOf(assembled) ?: format.contentLength,
    )
}

internal inline fun applyDecodedCiphersToPlayerResponse(
    response: PlayerResponse,
    decode: (signatures: List<String>, nParams: List<String>) -> DecodedCipherBatch?,
): PlayerResponse? {
    if (response.playabilityStatus.status != "OK") return null
    val streamingData = response.streamingData ?: return null
    val allFormats = streamingData.adaptiveFormats + streamingData.formats.orEmpty()
    val parsedByKey =
        allFormats.mapNotNull { format ->
            if (!format.isAudio || !format.url.isNullOrEmpty()) return@mapNotNull null
            val cipher = format.signatureCipher?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            parseSignatureCipher(cipher)?.let { cipher to it }
        }.toMap()
    val directNParams =
        allFormats.mapNotNull { format ->
            if (!format.isAudio) return@mapNotNull null
            val directUrl = format.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            extractNParameter(directUrl)
        }
    if (parsedByKey.isEmpty() && directNParams.isEmpty()) return null

    val signatures = parsedByKey.values.map { it.signature }.distinct()
    val nParameters = (parsedByKey.values.mapNotNull { it.nParameter } + directNParams).distinct()
    val batch = decode(signatures, nParameters) ?: return null

    var solvedAny = false
    val updatedAdaptive =
        streamingData.adaptiveFormats.map { format ->
            decodeFormatWithBatch(format, parsedByKey, batch)?.also { solvedAny = true } ?: format
        }
    val updatedFormats =
        streamingData.formats?.map { format ->
            decodeFormatWithBatch(format, parsedByKey, batch)?.also { solvedAny = true } ?: format
        }
    if (!solvedAny) return null
    return response.copy(
        streamingData =
            streamingData.copy(
                adaptiveFormats = updatedAdaptive,
                formats = updatedFormats,
            ),
    )
}
