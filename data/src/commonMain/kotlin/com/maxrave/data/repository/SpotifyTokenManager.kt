package com.maxrave.data.repository

import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.logger.Logger
import com.maxrave.spotify.Spotify
import com.maxrave.spotify.model.response.spotify.ClientTokenResponse
import com.maxrave.spotify.model.response.spotify.PersonalTokenResponse
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock

internal data class SpotifyTokenPair(
    val personalToken: String,
    val clientToken: String,
)

internal sealed interface SpotifyTokenResult {
    data class Valid(
        val tokens: SpotifyTokenPair,
    ) : SpotifyTokenResult

    data object MissingSpdc : SpotifyTokenResult

    data class Failure(
        val message: String,
    ) : SpotifyTokenResult
}

/**
 * Single-flight Spotify token coordinator shared across canvas and lyrics callers.
 *
 * Keeps an in-memory snapshot backed by [DataStoreManager], serializes refreshes behind a [Mutex]
 * with double-checked locking, refreshes client and personal tokens independently with a
 * [EXPIRY_SAFETY_MARGIN_MS] buffer, and persists refreshed tokens atomically inside [NonCancellable]
 * so rapid track skips cannot leave expiry timestamps unwritten.
 */
internal class SpotifyTokenManager(
    private val fetchClientToken: suspend () -> Result<ClientTokenResponse>,
    private val fetchPersonalToken: suspend (spdc: String) -> Result<PersonalTokenResponse>,
    private val clockMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    constructor(spotify: Spotify) : this(
        fetchClientToken = { spotify.getClientToken() },
        fetchPersonalToken = { spdc -> spotify.getPersonalTokenWithTotp(spdc) },
    )

    private data class CachedTokens(
        val spdc: String,
        val clientToken: String,
        val clientExpiresMs: Long,
        val personalToken: String,
        val personalExpiresMs: Long,
    )

    private val mutex = Mutex()

    @kotlin.concurrent.Volatile
    private var memoryCache: CachedTokens? = null

    suspend fun ensureValidTokens(
        dataStoreManager: DataStoreManager,
        logTag: String = "Auth",
    ): SpotifyTokenResult {
        val spdc = dataStoreManager.spdc.first()
        if (spdc.isEmpty()) {
            memoryCache = null
            return SpotifyTokenResult.MissingSpdc
        }

        val nowMs = clockMs()
        memoryCache?.takeIf { it.spdc == spdc && isTokenValid(it.clientToken, it.clientExpiresMs, nowMs) && isTokenValid(it.personalToken, it.personalExpiresMs, nowMs) }?.let {
            Logger.d(logTag, "Spotify tokens reused (memory)")
            return SpotifyTokenResult.Valid(SpotifyTokenPair(personalToken = it.personalToken, clientToken = it.clientToken))
        }

        return mutex.withLock {
            val lockedSpdc = dataStoreManager.spdc.first()
            if (lockedSpdc.isEmpty()) {
                memoryCache = null
                return@withLock SpotifyTokenResult.MissingSpdc
            }
            val checkNowMs = clockMs()

            // Re-check in-memory snapshot after acquiring the lock (single-flight fast path).
            memoryCache?.takeIf {
                it.spdc == lockedSpdc &&
                    isTokenValid(it.clientToken, it.clientExpiresMs, checkNowMs) &&
                    isTokenValid(it.personalToken, it.personalExpiresMs, checkNowMs)
            }?.let {
                Logger.d(logTag, "Spotify tokens reused (memory)")
                return@withLock SpotifyTokenResult.Valid(
                    SpotifyTokenPair(personalToken = it.personalToken, clientToken = it.clientToken),
                )
            }

            // Hydrate from DataStore (or existing partial memory cache for the same sp_dc).
            val cachedForSameSpdc = memoryCache?.takeIf { it.spdc == lockedSpdc }
            var clientToken =
                cachedForSameSpdc?.clientToken?.takeIf { it.isNotEmpty() }
                    ?: dataStoreManager.spotifyClientToken.first()
            var clientExpiresMs =
                cachedForSameSpdc?.clientExpiresMs?.takeIf { it > 0L }
                    ?: dataStoreManager.spotifyClientTokenExpires.first()
            var personalToken =
                cachedForSameSpdc?.personalToken?.takeIf { it.isNotEmpty() }
                    ?: dataStoreManager.spotifyPersonalToken.first()
            var personalExpiresMs =
                cachedForSameSpdc?.personalExpiresMs?.takeIf { it > 0L }
                    ?: dataStoreManager.spotifyPersonalTokenExpires.first()

            val clientValid = isTokenValid(clientToken, clientExpiresMs, checkNowMs)
            val personalValid = isTokenValid(personalToken, personalExpiresMs, checkNowMs)

            if (clientValid && personalValid) {
                memoryCache =
                    CachedTokens(
                        spdc = lockedSpdc,
                        clientToken = clientToken,
                        clientExpiresMs = clientExpiresMs,
                        personalToken = personalToken,
                        personalExpiresMs = personalExpiresMs,
                    )
                Logger.d(logTag, "Spotify tokens reused")
                return@withLock SpotifyTokenResult.Valid(
                    SpotifyTokenPair(personalToken = personalToken, clientToken = clientToken),
                )
            }

            var updatedClientToken: String? = null
            var updatedClientExpires: Long? = null
            var updatedPersonalToken: String? = null
            var updatedPersonalExpires: Long? = null

            if (!clientValid) {
                val clientResult = fetchClientToken()
                val granted =
                    clientResult.getOrElse { error ->
                        return@withLock SpotifyTokenResult.Failure(error.message ?: "Spotify client token failure")
                    }.grantedToken
                clientToken = granted.token
                clientExpiresMs = (granted.expiresAfterSeconds * 1000L) + clockMs()
                updatedClientToken = clientToken
                updatedClientExpires = clientExpiresMs
                Logger.d(logTag, "Spotify client token refreshed")
            }

            if (!personalValid) {
                val personalResult = fetchPersonalToken(lockedSpdc)
                val personalResp =
                    personalResult.getOrElse { error ->
                        // Persist client token if it was refreshed before personal token failed.
                        if (updatedClientToken != null) {
                            withContext(NonCancellable) {
                                dataStoreManager.saveSpotifyTokens(
                                    clientToken = updatedClientToken,
                                    clientTokenExpires = updatedClientExpires,
                                )
                            }
                        }
                        return@withLock SpotifyTokenResult.Failure(error.message ?: "Spotify personal token failure")
                    }
                personalToken = personalResp.accessToken
                personalExpiresMs = personalResp.accessTokenExpirationTimestampMs
                updatedPersonalToken = personalToken
                updatedPersonalExpires = personalExpiresMs
            }

            if (clientToken.isEmpty() || personalToken.isEmpty()) {
                return@withLock SpotifyTokenResult.Failure("Spotify tokens empty after refresh")
            }

            // Update RAM and persist atomically under NonCancellable so caller cancellation
            // (e.g. rapid track skip) never leaves expiry timestamps unsaved.
            withContext(NonCancellable) {
                memoryCache =
                    CachedTokens(
                        spdc = lockedSpdc,
                        clientToken = clientToken,
                        clientExpiresMs = clientExpiresMs,
                        personalToken = personalToken,
                        personalExpiresMs = personalExpiresMs,
                    )
                dataStoreManager.saveSpotifyTokens(
                    clientToken = updatedClientToken,
                    clientTokenExpires = updatedClientExpires,
                    personalToken = updatedPersonalToken,
                    personalTokenExpires = updatedPersonalExpires,
                )
            }

            SpotifyTokenResult.Valid(
                SpotifyTokenPair(personalToken = personalToken, clientToken = clientToken),
            )
        }
    }

    fun clearMemoryCache() {
        memoryCache = null
    }

    private fun isTokenValid(
        token: String,
        expiresMs: Long,
        nowMs: Long,
    ): Boolean = token.isNotEmpty() && expiresMs > (nowMs + EXPIRY_SAFETY_MARGIN_MS)

    companion object {
        internal const val EXPIRY_SAFETY_MARGIN_MS = 60_000L
    }
}
