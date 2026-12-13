package com.maxrave.ktorext

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.net.Proxy
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Process-wide OkHttp [ConnectionPool] and [Dispatcher] shared between Ktor (`getEngine()`)
 * and NewPipe / BravePipe extractors so TCP/TLS/HTTP2 connections to YouTube, InnerTube, and
 * GitHub/CDN hosts are reused across cold start and stream resolution.
 *
 * The backing [ExecutorService] ignores `shutdown()`/`shutdownNow()` because Ktor's
 * `OkHttpEngine.close()` calls `dispatcher.executorService.shutdown()` even when using a
 * `preconfigured` client; without this guard, closing any short-lived `HttpClient(getEngine())`
 * would permanently break every network request in the process with `executor rejected`.
 */
object SharedOkHttp {
    private val sharedExecutor: ExecutorService by lazy {
        val delegate =
            ThreadPoolExecutor(
                0,
                Int.MAX_VALUE,
                60L,
                TimeUnit.SECONDS,
                SynchronousQueue(),
                ThreadFactory { runnable ->
                    Thread(runnable, "SharedOkHttp Dispatcher").apply {
                        isDaemon = false
                    }
                },
            )
        NonShutdownExecutorService(delegate)
    }

    @Volatile
    private var initialized = false

    val baseClient: OkHttpClient by lazy {
        initialized = true
        OkHttpClient
            .Builder()
            .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
            .pingInterval(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .dispatcher(
                Dispatcher(sharedExecutor).apply {
                    maxRequests = 64
                    maxRequestsPerHost = 16
                },
            ).build()
    }

    fun evictAll() {
        if (initialized) {
            baseClient.connectionPool.evictAll()
        }
    }

    fun clientFor(proxy: Proxy?): OkHttpClient =
        if (proxy == null) {
            baseClient
        } else {
            baseClient.newBuilder().proxy(proxy).build()
        }
}

private class NonShutdownExecutorService(
    private val delegate: ExecutorService,
) : AbstractExecutorService() {
    override fun shutdown() = Unit

    override fun shutdownNow(): MutableList<Runnable> = mutableListOf()

    override fun isShutdown(): Boolean = false

    override fun isTerminated(): Boolean = false

    override fun awaitTermination(
        timeout: Long,
        unit: TimeUnit,
    ): Boolean = false

    override fun execute(command: Runnable) {
        delegate.execute(command)
    }
}
