package com.maxrave.common

import kotlin.concurrent.Volatile

internal expect class CoordinatorLock() {
    fun <T> withLock(block: () -> T): T
}

/**
 * Process-wide connection pool and connectivity coordinator shared across scraper, repository,
 * and Media3 layers without introducing cross-module dependencies.
 */
object NetworkCoordinator {
    private val lock = CoordinatorLock()
    private val evictHandlers = mutableListOf<() -> Unit>()
    private val networkListeners = mutableListOf<(online: Boolean, switched: Boolean) -> Unit>()
    private val activeMediaIdListeners = mutableListOf<(previousId: String?, newId: String?) -> Unit>()

    @Volatile
    var isOnline: Boolean = true

    @Volatile
    private var _activeMediaId: String? = null

    var activeMediaId: String?
        get() = _activeMediaId
        set(value) {
            val previous = _activeMediaId
            if (previous == value) return
            _activeMediaId = value
            val snapshot = lock.withLock { activeMediaIdListeners.toList() }
            for (listener in snapshot) {
                runCatching { listener(previous, value) }
            }
        }

    @Volatile
    private var lastTransportFailureMs: Long = 0L

    @Volatile
    private var lastOfflineDnsErrorMs: Long = 0L

    fun registerEvictHandler(handler: () -> Unit) {
        lock.withLock {
            if (handler !in evictHandlers) {
                evictHandlers.add(handler)
            }
        }
    }

    fun registerNetworkListener(listener: (online: Boolean, switched: Boolean) -> Unit) {
        lock.withLock {
            if (listener !in networkListeners) {
                networkListeners.add(listener)
            }
        }
    }

    fun registerActiveMediaIdListener(listener: (previousId: String?, newId: String?) -> Unit) {
        lock.withLock {
            if (listener !in activeMediaIdListeners) {
                activeMediaIdListeners.add(listener)
            }
        }
    }

    fun evictAllPools() {
        val snapshot = lock.withLock { evictHandlers.toList() }
        for (handler in snapshot) {
            runCatching { handler() }
        }
    }

    fun onNetworkChanged(
        online: Boolean,
        switched: Boolean,
        evictPools: Boolean = true,
    ) {
        isOnline = online
        if (online || switched) {
            lastTransportFailureMs = 0L
            lastOfflineDnsErrorMs = 0L
        }
        if (evictPools) {
            evictAllPools()
        }
        val snapshot = lock.withLock { networkListeners.toList() }
        for (listener in snapshot) {
            runCatching { listener(online, switched) }
        }
    }

    fun recordTransportFailure(nowMs: Long) {
        lastTransportFailureMs = nowMs
    }

    fun clearTransportFailure() {
        lastTransportFailureMs = 0L
        lastOfflineDnsErrorMs = 0L
    }

    fun isRecentTransportFailure(
        nowMs: Long,
        windowMs: Long = 15_000L,
    ): Boolean {
        val last = lastTransportFailureMs
        return last > 0L && nowMs >= last && (nowMs - last) < windowMs
    }

    /**
     * Records a DNS/offline error ONLY when it occurred against official YouTube hosts
     * (`youtube.com` / `music.youtube.com` / `googlevideo.com`) — never for third-party mirrors
     * such as `pipepipe.dev`.
     */
    fun recordOfflineOrDnsError(
        nowMs: Long,
        error: Throwable? = null,
        knownOfficialYouTubeHost: Boolean = false,
    ): Boolean {
        if (!isOfficialYouTubeHostError(error, knownOfficialYouTubeHost)) return false
        lastOfflineDnsErrorMs = nowMs
        return true
    }

    fun clearOfflineOrDnsError() {
        lastOfflineDnsErrorMs = 0L
    }

    fun isRecentOfflineOrDnsError(
        nowMs: Long,
        windowMs: Long = 15_000L,
    ): Boolean {
        val last = lastOfflineDnsErrorMs
        return last > 0L && nowMs >= last && (nowMs - last) < windowMs
    }

    fun isOfficialYouTubeHostError(
        error: Throwable?,
        knownOfficialYouTubeHost: Boolean = false,
    ): Boolean {
        var current = error
        var depth = 0
        var sawOfficialHost = false
        while (current != null && depth < 8) {
            val msg = current.message.orEmpty().lowercase()
            if (msg.contains("pipepipe.dev") ||
                msg.contains("returnyoutubedislikeapi") ||
                msg.contains("music.apple.com") ||
                msg.contains("lrclib") ||
                msg.contains("sponsor.ajay.app")
            ) {
                return false
            }
            if (msg.contains("music.youtube.com") ||
                msg.contains("www.youtube.com") ||
                msg.contains("youtube.com") ||
                msg.contains("googlevideo.com")
            ) {
                sawOfficialHost = true
            }
            current = current.cause
            depth++
        }
        return sawOfficialHost || knownOfficialYouTubeHost
    }

    fun isOfflineNetworkError(error: Throwable?): Boolean {
        var current = error
        var depth = 0
        while (current != null && depth < 8) {
            val className = current::class.simpleName.orEmpty()
            if (className == "UnknownHostException" ||
                className == "UnresolvedAddressException" ||
                className == "NoRouteToHostException"
            ) {
                return true
            }
            val msg = current.message.orEmpty()
            if (msg.contains("Unable to resolve host", ignoreCase = true) ||
                msg.contains("No address associated with hostname", ignoreCase = true) ||
                msg.contains("Network is unreachable", ignoreCase = true) ||
                msg.contains("ENETUNREACH", ignoreCase = true)
            ) {
                return true
            }
            current = current.cause
            depth++
        }
        return false
    }

    fun isTransientNetworkError(error: Throwable?): Boolean {
        if (error == null) return false
        if (isOfflineNetworkError(error)) return true
        var current = error
        var depth = 0
        while (current != null && depth < 8) {
            val className = current::class.simpleName.orEmpty()
            if (className == "SocketTimeoutException" ||
                className == "ConnectException" ||
                className == "SocketException" ||
                className == "InterruptedIOException" ||
                className == "SSLException" ||
                className == "EOFException" ||
                className == "HttpRequestTimeoutException" ||
                className == "ConnectTimeoutException"
            ) {
                return true
            }
            val msg = current.message.orEmpty()
            if (msg.contains("timeout", ignoreCase = true) ||
                msg.contains("timed out", ignoreCase = true) ||
                msg.contains("failed to connect", ignoreCase = true) ||
                msg.contains("connection reset", ignoreCase = true) ||
                msg.contains("broken pipe", ignoreCase = true) ||
                msg.contains("software caused connection abort", ignoreCase = true)
            ) {
                return true
            }
            current = current.cause
            depth++
        }
        return false
    }

    fun resetForTest() {
        lock.withLock {
            evictHandlers.clear()
            networkListeners.clear()
            activeMediaIdListeners.clear()
        }
        isOnline = true
        _activeMediaId = null
        lastTransportFailureMs = 0L
        lastOfflineDnsErrorMs = 0L
    }
}
