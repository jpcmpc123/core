package com.maxrave.domain.data.player

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackCorruptionPolicyTest {
    @Test
    fun isContainerCorruptionError_detectsMatroskaVarintAndParsingFailures() {
        assertTrue(
            PlaybackCorruptionPolicy.isContainerCorruptionError(
                errorCode = 2000,
                causeChainMessages = listOf("Source error", "Unexpected IllegalStateException: No valid varint length mask found"),
                causeChainClassNames = listOf("UnexpectedLoaderException", "IllegalStateException"),
            ),
        )
        assertTrue(
            PlaybackCorruptionPolicy.isContainerCorruptionError(
                errorCode = PlaybackCorruptionPolicy.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                causeChainMessages = listOf("Malformed WebM"),
            ),
        )
        assertTrue(
            PlaybackCorruptionPolicy.isContainerCorruptionError(
                errorCode = 2000,
                causeChainMessages = listOf("Source error"),
                causeChainClassNames = listOf("UnrecognizedInputFormatException"),
            ),
        )
        assertTrue(
            PlaybackCorruptionPolicy.isContainerCorruptionError(
                errorCode = 2000,
                causeChainMessages = listOf("Source error"),
                causeChainClassNames = listOf("ParserException"),
            ),
        )
    }

    @Test
    fun isContainerCorruptionError_ignoresNetworkAndOfflineErrors() {
        assertFalse(
            PlaybackCorruptionPolicy.isContainerCorruptionError(
                errorCode = 2001,
                causeChainMessages = listOf("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED", "Unable to resolve host"),
                causeChainClassNames = listOf("UnknownHostException"),
            ),
        )
        assertFalse(
            PlaybackCorruptionPolicy.isContainerCorruptionError(
                errorCode = 2000,
                causeChainMessages = listOf("Source error", "Offline while resolving stream URL for U-1H55pmK78"),
                causeChainClassNames = listOf("OfflineStreamException"),
            ),
        )
        assertFalse(
            PlaybackCorruptionPolicy.isContainerCorruptionError(
                errorCode = 2004,
                causeChainMessages = listOf("Response code: 403"),
                causeChainClassNames = listOf("InvalidResponseCodeException"),
            ),
        )
    }

    @Test
    fun corruptionRecoveryTracker_enforcesSingleShotBudgetPerTrack() {
        val tracker = CorruptionRecoveryTracker(maxTrackedIds = 2)
        assertTrue(tracker.canAttemptRecovery("Ic5vxw3eijY"))
        tracker.markAttempted("Ic5vxw3eijY")
        assertFalse(tracker.canAttemptRecovery("Ic5vxw3eijY"))

        // Different track still gets its 1 shot
        assertTrue(tracker.canAttemptRecovery("otherTrack"))
        tracker.markAttempted("otherTrack")
        assertFalse(tracker.canAttemptRecovery("otherTrack"))

        // Clearing restores budget
        tracker.clear("Ic5vxw3eijY")
        assertTrue(tracker.canAttemptRecovery("Ic5vxw3eijY"))

        // Blank/null IDs never attempt
        assertFalse(tracker.canAttemptRecovery(null))
        assertFalse(tracker.canAttemptRecovery(""))
    }
}
