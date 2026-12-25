package com.maxrave.kotlinytmusicscraper.extractor

import com.maxrave.kotlinytmusicscraper.cipher.FaradayCipherEngine
import com.maxrave.kotlinytmusicscraper.cipher.InnerTubeLogLevel
import com.maxrave.kotlinytmusicscraper.cipher.InnerTubeLogger
import com.maxrave.ktorext.getEngine
import com.maxrave.logger.Logger
import dev.maxrave.pipepipe.extractor.exceptions.ParsingException
import dev.maxrave.pipepipe.extractor.services.youtube.YoutubeApiDecoder
import dev.maxrave.pipepipe.extractor.services.youtube.YoutubeJavaScriptDecoder
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Proxy
import java.util.concurrent.Executors

private const val TAG = "FaradayJsDecoder"
private const val JS_THREAD_STACK_BYTES = 32L * 1024L * 1024L
private const val FARADAY_CONNECT_TIMEOUT_MS = 5_000L
private const val FARADAY_SOCKET_TIMEOUT_MS = 6_000L
private const val FARADAY_REQUEST_TIMEOUT_MS = 8_000L
private const val FARADAY_CALL_TIMEOUT_MS = 4_000L

/**
 * Plugs [FaradayCipherEngine] into PipePipe as its local decoder, so signature and `n` challenges
 * are solved on the device instead of at `api.pipepipe.dev`.
 *
 * PipePipe keeps its own server call as the fallback: [YoutubeApiDecoder.decodeBatch] tries this
 * decoder first and drops through to the API when it throws. **Throwing is therefore the way to
 * hand a request back** — returning a half-filled result would be accepted as final and the missing
 * URLs would simply fail later, skipping the fallback entirely.
 */
internal class FaradayJsDecoder : YoutubeJavaScriptDecoder {
    /**
     * How the last decode was answered, for the log line in [Extractor].
     *
     * Process-wide rather than per-track: PipePipe hands the decoder a player id, never a video id,
     * so two tracks resolving at once cannot be told apart here. Good enough to see which path is
     * carrying the load, not for attributing a single stream.
     */
    @Volatile
    var lastOutcome: String = "unused"
        private set

    /** [lastOutcome] reduced to the three words a user can act on. */
    val lastOutcomeLabel: String
        get() =
            when {
                lastOutcome.startsWith("local") -> "local"
                lastOutcome.startsWith("fallback") -> "pipepipe.dev"
                else -> "cached"
            }

    /**
     * One thread, 32 MB of stack.
     *
     * YouTube's n-transform recurses far past what a default ~1 MB JVM thread holds, and QuickJS
     * runs it on the native stack. When it overruns, QuickJS does not reliably raise a JS error —
     * the process takes SIGSEGV with no hs_err file, because the crash is below the JVM.
     */
    private val jsThread =
        Executors
            .newSingleThreadExecutor { runnable -> Thread(null, runnable, "QuickJs", JS_THREAD_STACK_BYTES) }
            .asCoroutineDispatcher()

    private val cacheStore = FileFaradayCacheStore()
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engineLock = Any()

    @Volatile
    private var currentProxy: Proxy? = null
    private var engineProxy: Proxy? = null
    private var engineInstance: FaradayCipherEngine? = null

    private fun engine(): FaradayCipherEngine =
        synchronized(engineLock) {
            val proxy = currentProxy
            val existing = engineInstance
            if (existing != null && engineProxy == proxy) return existing
            val client =
                HttpClient(getEngine()) {
                    install(HttpTimeout) {
                        connectTimeoutMillis = FARADAY_CONNECT_TIMEOUT_MS
                        socketTimeoutMillis = FARADAY_SOCKET_TIMEOUT_MS
                        requestTimeoutMillis = FARADAY_REQUEST_TIMEOUT_MS
                    }
                    if (proxy != null) {
                        engine {
                            this.proxy = proxy
                        }
                    }
                }
            FaradayCipherEngine(client, jsThread, bridgedLogger, cacheStore = cacheStore).also {
                engineProxy = proxy
                engineInstance = it
            }
        }

    fun setProxy(proxy: Proxy?) {
        synchronized(engineLock) {
            currentProxy = proxy
            if (engineInstance != null && engineProxy != proxy) {
                engineInstance = null
            }
        }
    }

    override fun getPlayerData(videoId: String): YoutubeJavaScriptDecoder.PlayerData {
        val info =
            runBlocking {
                withTimeoutOrNull(FARADAY_CALL_TIMEOUT_MS) { engine().playerInfo() }
            } ?: run {
                lastOutcome = "fallback:timeout-or-no-player-metadata"
                throw ParsingException("Faraday: timeout or no player metadata")
            }
        return YoutubeJavaScriptDecoder.PlayerData(info.playerId, info.signatureTimestamp)
    }

    override fun decodeBatch(
        playerId: String,
        signatures: List<String>?,
        throttlingParameters: List<String>?,
    ): YoutubeApiDecoder.BatchDecodeResult {
        val wantedSignatures = signatures.orEmpty().distinct()
        val wantedNParameters = throttlingParameters.orEmpty().distinct()
        val result =
            runBlocking {
                withTimeoutOrNull(FARADAY_CALL_TIMEOUT_MS) {
                    engine().decode(playerId, wantedSignatures, wantedNParameters)
                }
            } ?: run {
                lastOutcome = "fallback:timeout"
                throw ParsingException("Faraday: timeout")
            }

        // All or nothing: one unsolved challenge means the player table is stale or the script
        // changed shape, and both are reasons to let the whole batch go to the API rather than
        // ship a URL that will come back 403.
        val missing =
            wantedSignatures.count { it !in result.signatures } +
                wantedNParameters.count { it !in result.nParameters }
        val wanted = wantedSignatures.size + wantedNParameters.size
        if (missing > 0) {
            lastOutcome = "fallback:$missing-of-$wanted-unsolved"
            throw ParsingException("Faraday: $missing of $wanted unsolved")
        }
        lastOutcome = "local:sig=${wantedSignatures.size},n=${wantedNParameters.size}"
        Logger.d(TAG, "solved $wanted locally (sig=${wantedSignatures.size} n=${wantedNParameters.size})")
        return YoutubeApiDecoder.BatchDecodeResult(result.signatures, result.nParameters)
    }

    /** Discard the cached player table and solver asynchronously so callers never block waiting for JS/net locks. */
    fun invalidateAsync() {
        backgroundScope.launch {
            runCatching { engine().invalidate() }
        }
    }

    /** Discard the cached player table and solver after the CDN rejected a URL we deciphered. */
    fun invalidate() = runBlocking { engine().invalidate() }

    /** Pay the engine's one-time setup ahead of the first decode; see [FaradayCipherEngine.warmUp]. */
    fun warmUp() = runBlocking { engine().warmUp() }

    @Volatile
    private var cachedSignatureTimestampValue: Int? = null

    fun cachedSignatureTimestamp(): Int? = cachedSignatureTimestampValue

    fun signatureTimestampOrNull(): Int? =
        runCatching {
            runBlocking {
                withTimeoutOrNull(FARADAY_CALL_TIMEOUT_MS) {
                    engine().playerInfo()?.signatureTimestamp?.also {
                        cachedSignatureTimestampValue = it
                    }
                }
            }
        }.getOrNull()

    fun decodeBatchOrNull(
        signatures: List<String>,
        nParameters: List<String>,
    ): DecodedCipherBatch? =
        runCatching {
            val wantedSignatures = signatures.distinct()
            val wantedN = nParameters.distinct()
            runBlocking {
                withTimeoutOrNull(FARADAY_CALL_TIMEOUT_MS) {
                    val info = engine().playerInfo() ?: return@withTimeoutOrNull null
                    cachedSignatureTimestampValue = info.signatureTimestamp
                    val result = engine().decode(info.playerId, wantedSignatures, wantedN)
                    DecodedCipherBatch(result.signatures, result.nParameters)
                }
            }
        }.getOrNull()

    private val bridgedLogger =
        InnerTubeLogger { event ->
            val message = event.message + event.details.entries.joinToString(prefix = " [", postfix = "]") { "${it.key}=${it.value}" }
            when (event.level) {
                InnerTubeLogLevel.DEBUG -> Logger.d(TAG, message)
                InnerTubeLogLevel.INFO -> Logger.i(TAG, message)
                InnerTubeLogLevel.WARN -> Logger.w(TAG, message)
                InnerTubeLogLevel.ERROR -> Logger.e(TAG, message)
            }
        }
}
