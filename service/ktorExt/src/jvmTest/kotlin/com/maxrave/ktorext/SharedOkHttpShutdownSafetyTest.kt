package com.maxrave.ktorext

import io.ktor.client.HttpClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SharedOkHttpShutdownSafetyTest {
    @Test
    fun closingOneKtorClientDoesNotShutdownSharedOkHttpExecutor() {
        val shortLived = HttpClient(getEngine())
        shortLived.close()

        val executor = SharedOkHttp.baseClient.dispatcher.executorService
        assertFalse(executor.isShutdown)
        assertFalse(executor.isTerminated)

        val ran = CountDownLatch(1)
        executor.execute { ran.countDown() }
        assertTrue(ran.await(2, TimeUnit.SECONDS))
    }
}
