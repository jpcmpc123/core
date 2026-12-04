package com.maxrave.spotify.auth

import com.maxrave.spotify.SpotifyClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue

class SpotifyAuthTest {
    @Test
    fun rethrowsCancellationInsteadOfReturningFailureResult() {
        runBlocking {
            val auth = SpotifyAuth(SpotifyClient())
            val job = kotlinx.coroutines.Job()
            job.cancel()
            val thrown =
                runCatching {
                    kotlinx.coroutines.withContext(job) {
                        auth.getTotpSecret()
                    }
                }.exceptionOrNull()
            assertTrue(thrown is CancellationException, "Expected CancellationException to propagate, got $thrown")
        }
    }
}
