package com.maxrave.domain.data.player

import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

/**
 * Lock-free, zero-allocation telemetry bridge carrying the active limiter's Gain Reduction (<= 0 dB).
 * Published once per audio buffer (~10-20 ms) and polled at 100 ms ONLY while the EQ UI is visible.
 */
object EqualizerMeterTelemetry {
    const val DEFAULT_STALE_AFTER_MS: Long = 350L

    private val clockOrigin = TimeSource.Monotonic.markNow()

    @Volatile
    private var gainReductionDb: Float = 0f

    @Volatile
    private var lastUpdateElapsedMs: Long = -1L

    fun publish(
        grDb: Float,
        elapsedMs: Long = clockOrigin.elapsedNow().inWholeMilliseconds,
    ) {
        gainReductionDb = if (grDb.isFinite() && grDb < -0.01f) grDb.coerceIn(-24f, 0f) else 0f
        lastUpdateElapsedMs = elapsedMs
    }

    fun reset() {
        lastUpdateElapsedMs = -1L
        gainReductionDb = 0f
    }

    fun readFresh(
        staleAfterMs: Long = DEFAULT_STALE_AFTER_MS,
        nowElapsedMs: Long = clockOrigin.elapsedNow().inWholeMilliseconds,
    ): Float {
        val ts = lastUpdateElapsedMs
        if (ts < 0L || nowElapsedMs - ts > staleAfterMs) return 0f
        return gainReductionDb
    }
}
