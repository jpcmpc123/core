package com.maxrave.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StreamRepositoryCoalescingTest {
    @Test
    fun threeConcurrentCallsExecuteResolverOnceAndShareOutcome() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val coalescer = InFlightStreamCoalescer<StreamResolveKey, StreamResolveOutcome>(scope)
                val calls = AtomicInteger(0)
                val gate = CompletableDeferred<Unit>()
                val key = StreamResolveKey("MurbZWwTG70", isVideo = false, muxed = false, itag = 251, videoItag = 137, preferredAudioLanguage = "pt")

                val d1 =
                    async {
                        coalescer.getOrStart(key) {
                            calls.incrementAndGet()
                            gate.await()
                            StreamResolveOutcome(url = "https://example.com/audio.webm")
                        }
                    }
                val d2 =
                    async {
                        coalescer.getOrStart(key) {
                            calls.incrementAndGet()
                            gate.await()
                            StreamResolveOutcome(url = "https://example.com/audio.webm")
                        }
                    }
                val d3 =
                    async {
                        coalescer.getOrStart(key) {
                            calls.incrementAndGet()
                            gate.await()
                            StreamResolveOutcome(url = "https://example.com/audio.webm")
                        }
                    }

                delay(50L)
                assertEquals(1, calls.get())
                gate.complete(Unit)

                val results = awaitAll(d1, d2, d3)
                assertEquals(1, calls.get())
                assertTrue(results.all { it.url == "https://example.com/audio.webm" })
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun cancellingFirstSubscriberDoesNotCancelSecondSubscriber() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val coalescer = InFlightStreamCoalescer<StreamResolveKey, StreamResolveOutcome>(scope)
                val calls = AtomicInteger(0)
                val started = CompletableDeferred<Unit>()
                val gate = CompletableDeferred<Unit>()
                val cancelledInside = CompletableDeferred<Boolean>()
                val key = StreamResolveKey("s6InlBsym3g", isVideo = false, muxed = false, itag = 251, videoItag = 137, preferredAudioLanguage = "en")

                val first =
                    async {
                        coalescer.getOrStart(key) {
                            calls.incrementAndGet()
                            started.complete(Unit)
                            try {
                                gate.await()
                                StreamResolveOutcome(url = "https://example.com/shared.webm")
                            } catch (e: CancellationException) {
                                cancelledInside.complete(true)
                                throw e
                            }
                        }
                    }
                started.await()
                val second =
                    async {
                        coalescer.getOrStart(key) {
                            calls.incrementAndGet()
                            StreamResolveOutcome(url = "https://example.com/wrong.webm")
                        }
                    }
                delay(50L)

                // Cancel the first caller (e.g. player skip); download must still succeed.
                first.cancel()
                delay(30L)
                assertFalse(cancelledInside.isCompleted)

                gate.complete(Unit)
                val result = withTimeout(2_000L) { second.await() }
                assertEquals(1, calls.get())
                assertEquals("https://example.com/shared.webm", result.url)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun unrecoverableAndOfflineOutcomesPropagateToAllWaiters() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val coalescer = InFlightStreamCoalescer<StreamResolveKey, StreamResolveOutcome>(scope)
                val gate = CompletableDeferred<Unit>()
                val key = StreamResolveKey("CsRO0Yqe7Ic", isVideo = false, muxed = false, itag = 251, videoItag = 137, preferredAudioLanguage = null)

                val d1 =
                    async {
                        coalescer.getOrStart(key) {
                            gate.await()
                            StreamResolveOutcome(
                                url = null,
                                unrecoverableReason = "YouTube refused CsRO0Yqe7Ic (LOGIN_REQUIRED): This video is private",
                                offlineDetected = true,
                            )
                        }
                    }
                val d2 =
                    async {
                        coalescer.getOrStart(key) {
                            gate.await()
                            StreamResolveOutcome(url = "unexpected")
                        }
                    }
                delay(40L)
                gate.complete(Unit)

                val results = awaitAll(d1, d2)
                assertTrue(results.all { it.url == null })
                assertTrue(results.all { it.offlineDetected })
                assertTrue(results.all { it.unrecoverableReason?.contains("private") == true })
            } finally {
                scope.cancel()
            }
        }
}
