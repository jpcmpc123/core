package com.maxrave.data.repository

import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.spotify.model.response.spotify.ClientTokenResponse
import com.maxrave.spotify.model.response.spotify.PersonalTokenResponse
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class SpotifyTokenManagerTest {
    private class FakeSpotifyStore(
        spdcInitial: String = "spdc_cookie_1",
        clientTokenInitial: String = "",
        clientExpiresInitial: Long = 0L,
        personalTokenInitial: String = "",
        personalExpiresInitial: Long = 0L,
    ) {
        val spdc = MutableStateFlow(spdcInitial)
        val clientToken = MutableStateFlow(clientTokenInitial)
        val clientExpires = MutableStateFlow(clientExpiresInitial)
        val personalToken = MutableStateFlow(personalTokenInitial)
        val personalExpires = MutableStateFlow(personalExpiresInitial)
        val atomicSaves = AtomicInteger(0)

        val proxy: DataStoreManager =
            Proxy.newProxyInstance(
                DataStoreManager::class.java.classLoader,
                arrayOf(DataStoreManager::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getSpdc" -> spdc
                    "getSpotifyClientToken" -> clientToken
                    "getSpotifyClientTokenExpires" -> clientExpires
                    "getSpotifyPersonalToken" -> personalToken
                    "getSpotifyPersonalTokenExpires" -> personalExpires
                    "setSpotifyClientToken" -> {
                        clientToken.value = args[0] as String
                        Unit
                    }
                    "setSpotifyClientTokenExpires" -> {
                        clientExpires.value = args[0] as Long
                        Unit
                    }
                    "setSpotifyPersonalToken" -> {
                        personalToken.value = args[0] as String
                        Unit
                    }
                    "setSpotifyPersonalTokenExpires" -> {
                        personalExpires.value = args[0] as Long
                        Unit
                    }
                    "saveSpotifyTokens" -> {
                        atomicSaves.incrementAndGet()
                        (args[0] as String?)?.let { clientToken.value = it }
                        (args[1] as Long?)?.let { clientExpires.value = it }
                        (args[2] as String?)?.let { personalToken.value = it }
                        (args[3] as Long?)?.let { personalExpires.value = it }
                        Unit
                    }
                    else -> throw UnsupportedOperationException("Unexpected call: ${method.name}")
                }
            } as DataStoreManager
    }

    private fun clientResponse(
        token: String,
        expiresAfterSec: Int = 3600,
    ) = ClientTokenResponse(
        responseType = "RESPONSE_TYPE_GRANTED_TOKEN_RESPONSE",
        grantedToken =
            ClientTokenResponse.GrantedToken(
                token = token,
                expiresAfterSeconds = expiresAfterSec,
                refreshAfterSeconds = expiresAfterSec / 2,
                domains = emptyList(),
            ),
    )

    private fun personalResponse(
        token: String,
        expiresAtMs: Long,
    ) = PersonalTokenResponse(
        accessToken = token,
        accessTokenExpirationTimestampMs = expiresAtMs,
        isAnonymous = false,
        clientId = "client",
    )

    @Test
    fun concurrentCallersShareSingleFlightRefreshAndReuseMemory() =
        runBlocking {
            val nowMs = 1_000_000L
            val clientCalls = AtomicInteger(0)
            val personalCalls = AtomicInteger(0)
            val store = FakeSpotifyStore()

            val manager =
                SpotifyTokenManager(
                    fetchClientToken = {
                        clientCalls.incrementAndGet()
                        delay(40)
                        Result.success(clientResponse("client_tok_1", 3600))
                    },
                    fetchPersonalToken = {
                        personalCalls.incrementAndGet()
                        delay(40)
                        Result.success(personalResponse("personal_tok_1", nowMs + 3_600_000L))
                    },
                    clockMs = { nowMs },
                )

            val results =
                (1..6).map {
                    async { manager.ensureValidTokens(store.proxy) }
                }.awaitAll()

            results.forEach { res ->
                val valid = assertIs<SpotifyTokenResult.Valid>(res)
                assertEquals("client_tok_1", valid.tokens.clientToken)
                assertEquals("personal_tok_1", valid.tokens.personalToken)
            }
            assertEquals(1, clientCalls.get())
            assertEquals(1, personalCalls.get())
            assertEquals(1, store.atomicSaves.get())

            // Subsequent call reuses memory without touching network.
            val reused = assertIs<SpotifyTokenResult.Valid>(manager.ensureValidTokens(store.proxy))
            assertEquals("personal_tok_1", reused.tokens.personalToken)
            assertEquals(1, clientCalls.get())
            assertEquals(1, personalCalls.get())
        }

    @Test
    fun independentRenewalRefreshesOnlyExpiredTokenAndAppliesSafetyMargin(): Unit =
        runBlocking {
            var nowMs = 1_000_000L
            val clientCalls = AtomicInteger(0)
            val personalCalls = AtomicInteger(0)
            // Client token valid for 1h, personal token within 60s safety margin (30s left).
            val store =
                FakeSpotifyStore(
                    clientTokenInitial = "existing_client",
                    clientExpiresInitial = nowMs + 3_600_000L,
                    personalTokenInitial = "expiring_personal",
                    personalExpiresInitial = nowMs + 30_000L,
                )

            val manager =
                SpotifyTokenManager(
                    fetchClientToken = {
                        clientCalls.incrementAndGet()
                        Result.success(clientResponse("new_client", 3600))
                    },
                    fetchPersonalToken = {
                        personalCalls.incrementAndGet()
                        Result.success(personalResponse("new_personal", nowMs + 3_600_000L))
                    },
                    clockMs = { nowMs },
                )

            val valid = assertIs<SpotifyTokenResult.Valid>(manager.ensureValidTokens(store.proxy))
            assertEquals("existing_client", valid.tokens.clientToken)
            assertEquals("new_personal", valid.tokens.personalToken)
            assertEquals(0, clientCalls.get())
            assertEquals(1, personalCalls.get())

            // Switching sp_dc invalidates memory cache cleanly.
            store.spdc.value = ""
            assertIs<SpotifyTokenResult.MissingSpdc>(manager.ensureValidTokens(store.proxy))
        }

    @Test
    fun callerCancellationAfterHttpStillPersistsTokensAtomically() =
        runBlocking {
            val nowMs = 2_000_000L
            val store = FakeSpotifyStore()
            var cancelTrigger: (() -> Unit)? = null

            val manager =
                SpotifyTokenManager(
                    fetchClientToken = {
                        Result.success(clientResponse("c_persist", 3600))
                    },
                    fetchPersonalToken = {
                        val resp = personalResponse("p_persist", nowMs + 3_600_000L)
                        // Cancel caller right as HTTP returns (simulating rapid track skip).
                        cancelTrigger?.invoke()
                        Result.success(resp)
                    },
                    clockMs = { nowMs },
                )

            val job =
                launch {
                    manager.ensureValidTokens(store.proxy)
                }
            cancelTrigger = { job.cancel() }
            job.join()

            assertEquals("c_persist", store.clientToken.value)
            assertEquals("p_persist", store.personalToken.value)
            assertEquals(nowMs + 3_600_000L, store.personalExpires.value)
            assertEquals(1, store.atomicSaves.get())
        }
}
