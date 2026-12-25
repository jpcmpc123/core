package com.maxrave.data.repository

import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SongRepositoryCommentsTest {
    @Test
    fun offlineAndUnknownHostErrorsLogAsWarningWithoutStacktrace() {
        assertTrue(shouldLogCommentsAsOfflineWarning(isOnline = false, error = RuntimeException("any")))
        assertTrue(
            shouldLogCommentsAsOfflineWarning(
                isOnline = true,
                error = UnknownHostException("music.youtube.com"),
            ),
        )
        assertTrue(
            shouldLogCommentsAsOfflineWarning(
                isOnline = true,
                error = RuntimeException("Unable to resolve host \"music.youtube.com\""),
            ),
        )
        assertFalse(shouldLogCommentsAsOfflineWarning(isOnline = true, error = RuntimeException("HTTP 500")))
    }
}
