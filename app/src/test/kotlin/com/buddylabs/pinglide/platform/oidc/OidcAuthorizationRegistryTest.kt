package com.buddylabs.pinglide.platform.oidc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.Assert.assertTrue
import org.junit.Test

class OidcAuthorizationRegistryTest {
    @Test
    fun expiryFailsThePendingBrowserContinuation() = runBlocking {
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            suspendCancellableCoroutine<BrowserResult> { continuation ->
                OidcAuthorizationRegistry.register("expired", continuation)
            }
        }

        OidcAuthorizationRegistry.expire("expired")

        val failure = runCatching { pending.await() }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(pending.isCompleted)
    }
}
