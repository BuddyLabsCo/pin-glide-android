package com.buddylabs.pinglide.domain.identity

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CredentialRenewalTest {
    @Test
    fun concurrentAccessSharesOneRenewalAndRetransmitsLostResponseOnce() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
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
            var backoffs = 0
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
            val renewal = CredentialRenewal(
                store,
                service,
                scope,
                Clock.fixed(now, ZoneOffset.UTC),
                retransmitBackoff = { backoffs++ }
            )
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
            assertEquals(1, backoffs)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun preSendInitialFailureClearsRenewalAndNextCallRecoversWithoutRetransmit() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val now = Instant.parse("2030-01-01T00:00:00Z")
            val clock = MutableClock(now)
            val initial = identity(now)
            val store = LogoutRaceStore(IdentitySnapshot(1, initial))
            val requests = mutableListOf<RenewalOperation>()
            var backoffs = 0
            var failing = true
            val replacement = rotated(initial, now)
            val renewal = CredentialRenewal(
                store,
                { _, operation ->
                    requests += operation
                    if (failing) {
                        failing = false
                        throw RenewalServiceException(RenewalFailure.NotSent)
                    }
                    RenewalReply(operation.operationId, operation.attempt.toLong(), replacement)
                },
                scope,
                clock,
                retransmitBackoff = { backoffs++ }
            )

            val failure = runCatching {
                renewal.authorize(CredentialAccess.Management)
            }.exceptionOrNull()

            assertEquals(
                AuthorizationState.TemporarilyUnavailable,
                (failure as AuthorizationException).outcome
            )
            assertEquals(AuthorizationState.TemporarilyUnavailable, renewal.state.value)
            assertEquals(listOf(0), requests.map { it.attempt })
            assertEquals(0, backoffs)
            assertNull(store.snapshot.renewal)
            assertEquals(RefreshState.Active, store.snapshot.refreshState)
            assertEquals(1L, store.snapshot.generation)

            val authorized = renewal.authorize(CredentialAccess.Management)
            assertEquals(replacement, authorized.identity)
            assertEquals(AuthorizationState.Ready, renewal.state.value)
            assertEquals(listOf(0, 0), requests.map { it.attempt })
            assertNotEquals(requests[0].operationId, requests[1].operationId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun preSendRetransmitFailureRevertsToInitialAttemptAndRecoversWithinWindow() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val now = Instant.parse("2030-01-01T00:00:00Z")
            val initial = identity(now)
            val store = LogoutRaceStore(IdentitySnapshot(1, initial))
            val requests = mutableListOf<RenewalOperation>()
            var backoffs = 0
            val replacement = rotated(initial, now)
            val renewal = CredentialRenewal(
                store,
                { _, operation ->
                    requests += operation
                    when {
                        operation.attempt == 0 ->
                            throw RenewalServiceException(RenewalFailure.Uncertain)

                        requests.size == 2 ->
                            throw RenewalServiceException(RenewalFailure.NotSent)

                        else -> RenewalReply(
                            operation.operationId,
                            operation.attempt.toLong(),
                            replacement
                        )
                    }
                },
                scope,
                Clock.fixed(now, ZoneOffset.UTC),
                retransmitBackoff = { backoffs++ }
            )

            val failure = runCatching {
                renewal.authorize(CredentialAccess.Management)
            }.exceptionOrNull()

            assertEquals(
                AuthorizationState.TemporarilyUnavailable,
                (failure as AuthorizationException).outcome
            )
            assertEquals(listOf(0, 1), requests.map { it.attempt })
            assertEquals(1, requests.map { it.operationId }.distinct().size)
            assertEquals(1, backoffs)
            val reverted = checkNotNull(store.snapshot.renewal)
            assertEquals(0, reverted.attempt)
            assertEquals(requests[0].operationId, reverted.operationId)
            assertEquals(requests[0].startedAt, reverted.startedAt)

            val authorized = renewal.authorize(CredentialAccess.Management)
            assertEquals(listOf(0, 1, 1), requests.map { it.attempt })
            assertEquals(1, requests.map { it.operationId }.distinct().size)
            assertEquals(replacement, authorized.identity)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun repeatedRetryInsideThirtyToFortySecondMarginKeepsOperationId() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val now = Instant.parse("2030-01-01T00:00:00Z")
            val clock = MutableClock(now)
            val initial = identity(now)
            val store = LogoutRaceStore(IdentitySnapshot(1, initial))
            val requests = mutableListOf<RenewalOperation>()
            var backoffs = 0
            val replacement = rotated(initial, now)
            val renewal = CredentialRenewal(
                store,
                { _, operation ->
                    requests += operation
                    if (requests.size == 3) {
                        RenewalReply(operation.operationId, operation.attempt.toLong(), replacement)
                    } else {
                        throw RenewalServiceException(RenewalFailure.Uncertain)
                    }
                },
                scope,
                clock,
                retransmitBackoff = { backoffs++ }
            )

            val failure = runCatching {
                renewal.authorize(CredentialAccess.Management)
            }.exceptionOrNull()

            assertEquals(
                AuthorizationState.TemporarilyUnavailable,
                (failure as AuthorizationException).outcome
            )
            assertEquals(listOf(0, 1), requests.map { it.attempt })
            assertEquals(1, checkNotNull(store.snapshot.renewal).attempt)

            clock.now = now.plusSeconds(35)
            val authorized = renewal.authorize(CredentialAccess.Management)
            assertEquals(replacement, authorized.identity)
            assertEquals(listOf(0, 1, 1), requests.map { it.attempt })
            assertEquals(1, requests.map { it.operationId }.distinct().size)
            assertEquals(1, backoffs)
            assertNull(store.snapshot.renewal)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun outagePastRecoveryWindowRotatesToFreshOperationAndRecovers() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val now = Instant.parse("2030-01-01T00:00:00Z")
            val clock = MutableClock(now)
            val initial = identity(now)
            val store = LogoutRaceStore(IdentitySnapshot(1, initial))
            val requests = mutableListOf<RenewalOperation>()
            val replacement = rotated(initial, now)
            val renewal = CredentialRenewal(
                store,
                { _, operation ->
                    requests += operation
                    if (requests.size == 3) {
                        RenewalReply(operation.operationId, operation.attempt.toLong(), replacement)
                    } else {
                        throw RenewalServiceException(RenewalFailure.Uncertain)
                    }
                },
                scope,
                clock,
                retransmitBackoff = {}
            )

            runCatching { renewal.authorize(CredentialAccess.Management) }
            assertEquals(listOf(0, 1), requests.map { it.attempt })
            clock.now = now.plusSeconds(41)

            val authorized = renewal.authorize(CredentialAccess.Management)
            assertEquals(replacement, authorized.identity)
            assertEquals(listOf(0, 1, 0), requests.map { it.attempt })
            assertEquals(requests[0].operationId, requests[1].operationId)
            assertNotEquals(requests[0].operationId, requests[2].operationId)
            assertNull(store.snapshot.renewal)
            assertEquals(AuthorizationState.Ready, renewal.state.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun committedPriorOperationRejectedAfterWindowRequiresLogin() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val now = Instant.parse("2030-01-01T00:00:00Z")
            val clock = MutableClock(now)
            val initial = identity(now)
            val store = LogoutRaceStore(IdentitySnapshot(1, initial))
            val requests = mutableListOf<RenewalOperation>()
            val renewal = CredentialRenewal(
                store,
                { _, operation ->
                    requests += operation
                    when (requests.size) {
                        1, 2 -> throw RenewalServiceException(RenewalFailure.Uncertain)
                        else -> throw RenewalServiceException(RenewalFailure.RefreshReuseDetected)
                    }
                },
                scope,
                clock,
                retransmitBackoff = {}
            )

            runCatching { renewal.authorize(CredentialAccess.Management) }
            clock.now = now.plusSeconds(41)
            val failure = runCatching {
                renewal.authorize(CredentialAccess.Management)
            }.exceptionOrNull()

            assertEquals(
                AuthorizationState.LoginRequired,
                (failure as AuthorizationException).outcome
            )
            assertEquals(AuthorizationState.LoginRequired, renewal.state.value)
            assertEquals(RefreshState.LoginRequired, store.snapshot.refreshState)
            assertEquals(listOf(0, 1, 0), requests.map { it.attempt })
            assertNotEquals(requests[0].operationId, requests[2].operationId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun authoritativeOperationConflictRequiresRecoveryDurably() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val now = Instant.parse("2030-01-01T00:00:00Z")
            val initial = identity(now)
            val store = LogoutRaceStore(IdentitySnapshot(1, initial))
            var requests = 0
            val renewal = CredentialRenewal(
                store,
                { _, _ ->
                    requests++
                    throw RenewalServiceException(RenewalFailure.RecoveryRequired)
                },
                scope,
                Clock.fixed(now, ZoneOffset.UTC),
                retransmitBackoff = { error("Unexpected backoff") }
            )

            val failure = runCatching {
                renewal.authorize(CredentialAccess.Management)
            }.exceptionOrNull()

            assertEquals(
                AuthorizationState.RecoveryRequired,
                (failure as AuthorizationException).outcome
            )
            assertEquals(AuthorizationState.RecoveryRequired, renewal.state.value)
            assertEquals(RefreshState.RecoveryRequired, store.snapshot.refreshState)
            assertEquals(1, requests)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun expiredRefreshCredentialRequiresLoginWithoutSending() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val now = Instant.parse("2030-01-01T00:00:00Z")
            val initial = identity(now, refreshExpiresIn = 0)
            val store = LogoutRaceStore(IdentitySnapshot(1, initial))
            var requests = 0
            val renewal = CredentialRenewal(
                store,
                { _, _ ->
                    requests++
                    error("Unexpected renewal")
                },
                scope,
                Clock.fixed(now, ZoneOffset.UTC),
                retransmitBackoff = { error("Unexpected backoff") }
            )

            val failure = runCatching {
                renewal.authorize(CredentialAccess.Management)
            }.exceptionOrNull()

            assertEquals(
                AuthorizationState.LoginRequired,
                (failure as AuthorizationException).outcome
            )
            assertEquals(RefreshState.LoginRequired, store.snapshot.refreshState)
            assertEquals(0, requests)
        } finally {
            scope.cancel()
        }
    }

    private class MutableClock(var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = now
    }

    private fun identity(now: Instant, refreshExpiresIn: Long = 86_400) = SenderIdentity(
        "account",
        "sender",
        ManagementCredential("management", now.plusSeconds(60).toString()),
        UploadCredential("upload", now.plusSeconds(60).toString()),
        RefreshCredential("refresh", now.plusSeconds(refreshExpiresIn).toString())
    )

    private fun rotated(original: SenderIdentity, now: Instant) = SenderIdentity(
        original.accountId,
        original.senderId,
        ManagementCredential("new-management", now.plusSeconds(3_600).toString()),
        UploadCredential("new-upload", now.plusSeconds(3_600).toString()),
        RefreshCredential("new-refresh", now.plusSeconds(86_400).toString())
    )
}
