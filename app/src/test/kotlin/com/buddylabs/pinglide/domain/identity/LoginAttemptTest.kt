package com.buddylabs.pinglide.domain.identity

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LoginAttemptTest {
    @Test
    fun commitGuardAllowsOneWrite() {
        val attempt = LoginAttempt()
        var writes = 0

        assertTrue(attempt.commit { writes++ })
        assertFalse(attempt.commit { writes++ })
        assertTrue(attempt.accepted)
        assertTrue(writes == 1)
    }

    @Test
    fun cancelledAttemptCannotPublishAWrite() {
        val attempt = LoginAttempt()
        var writes = 0
        attempt.cancel()

        assertFalse(attempt.commit { writes++ })
        assertFalse(attempt.accepted)
        assertTrue(writes == 0)
    }
}
