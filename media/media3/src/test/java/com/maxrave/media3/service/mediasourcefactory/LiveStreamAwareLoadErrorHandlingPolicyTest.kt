package com.maxrave.media3.service.mediasourcefactory

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.maxrave.media3.exoplayer.shouldRetryPlayerSourceError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.io.IOException

@OptIn(UnstableApi::class)
class LiveStreamAwareLoadErrorHandlingPolicyTest {
    private val dummyLoadEventInfo: LoadEventInfo by lazy {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null) as Unsafe
        unsafe.allocateInstance(LoadEventInfo::class.java) as LoadEventInfo
    }
    private val dummyMediaLoadData = MediaLoadData(C.DATA_TYPE_MEDIA)

    @Test
    fun offlineStreamExceptionIsDetectedDirectlyAndInCauseChain() {
        val direct = OfflineStreamException("Offline while resolving abc")
        val wrapped = IOException("Outer wrapper", direct)
        val regular = IOException("Transient socket reset")

        assertTrue(direct.isOfflineStreamFailure())
        assertTrue(wrapped.isOfflineStreamFailure())
        assertFalse(regular.isOfflineStreamFailure())
    }

    @Test
    fun policyReturnsTimeUnsetImmediatelyForOfflineStreamException() {
        val policy = LiveStreamAwareLoadErrorHandlingPolicy()
        val directInfo =
            LoadErrorHandlingPolicy.LoadErrorInfo(
                dummyLoadEventInfo,
                dummyMediaLoadData,
                OfflineStreamException("Offline while resolving DGaWBYDStCs"),
                1,
            )
        val wrappedInfo =
            LoadErrorHandlingPolicy.LoadErrorInfo(
                dummyLoadEventInfo,
                dummyMediaLoadData,
                IOException("Wrapped", OfflineStreamException("Offline while resolving DGaWBYDStCs")),
                1,
            )
        val retryableInfo =
            LoadErrorHandlingPolicy.LoadErrorInfo(
                dummyLoadEventInfo,
                dummyMediaLoadData,
                IOException("Transient network error"),
                1,
            )

        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(directInfo))
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(wrappedInfo))
        assertEquals(1_000L, policy.getRetryDelayMsFor(retryableInfo))
    }

    @Test
    fun offlineErrorNeverTriggersPlayerSourceRetry() {
        assertFalse(shouldRetryPlayerSourceError(isUnrecoverable = false, isOffline = true, isRetryableSource = true))
        assertFalse(shouldRetryPlayerSourceError(isUnrecoverable = true, isOffline = false, isRetryableSource = true))
        assertFalse(shouldRetryPlayerSourceError(isUnrecoverable = false, isOffline = false, isRetryableSource = false))
        assertTrue(shouldRetryPlayerSourceError(isUnrecoverable = false, isOffline = false, isRetryableSource = true))
    }
}
