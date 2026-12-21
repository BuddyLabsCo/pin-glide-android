package com.buddylabs.pinglide.domain.identity

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class CredentialRenewalTest {
    @Test
    fun concurrentAccessSharesOneRenewalAndRetransmitsLostResponseOnce() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            val now = Instant.parse("2030-01-01T00:00:00Z")
            val expiry = now.plusSeconds(3600).toString()
            val identity = SenderIdentity(
                "account",
                "sender",
                ManagementCredential("management", expiry),
                UploadCredential("upload", expiry),
                RefreshCredential("refresh", expiry)
            )
            val store = LogoutRaceStore(IdentitySnapshot(1, identity))
            val pause = LogoutRacePause()
            val requests = mutableListOf<RenewalOperation>()
            val replacement = SenderIdentity(
                identity.accountId,
                identity.senderId,
                identity.management,
                identity.upload,
                RefreshCredential("rotated-refresh", identity.refresh.expiresAt)
            )
            val service = RenewalService { credential, operation ->
                assertEquals(identity.refresh.token, credential.token)
                assertEquals(operation, store.snapshot.renewal)
                requests += operation
                if (operation.attempt == 0) {
                    pause.await()
                    throw RenewalServiceException(RenewalFailure.Uncertain)
                }
                RenewalReply(operation.operationId, operation.attempt.toLong(), replacement)
            }
            val renewal = CredentialRenewal(store, service, scope, Clock.fixed(now, ZoneOffset.UTC))
            val first = scope.async { renewal.authorize(CredentialAccess.Management, 1) }
            pause.entered.await()
            val second = scope.async(start = CoroutineStart.UNDISPATCHED) {
                renewal.authorize(CredentialAccess.Upload, 1)
            }
            pause.resume.complete(Unit)
            assertEquals(
                listOf(replacement, replacement),
                listOf(first.await().identity, second.await().identity)
            )
            assertEquals(listOf(0, 1), requests.map { it.attempt })
            assertEquals(1, requests.map { it.operationId }.distinct().size)
        } finally {
            scope.cancel()
        }
    }
}
