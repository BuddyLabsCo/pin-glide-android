package com.buddylabs.pinglide.domain.identity

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

class SenderRevocationTest {
    @Test
    fun cancelledBrowserProofDoesNotSubmitAndRetryRequestsNewContext() = withFixture {
        cancelAuthorization = true
        start()
        revocation.state.first { it?.notice == OwnerProofNotice.Cancelled }
        assertEquals(emptyList<Pair<String, String>>(), proofs)
        assertEquals(listOf("context-1"), authorizationContexts)

        cancelAuthorization = false
        firstReply = RevocationReply.Revoked
        revocation.verify()
        await(RevocationStep.Revoked)
        assertEquals(listOf("context-1", "context-2"), authorizationContexts)
        assertEquals(listOf("context-2" to "token-context-2"), proofs)
    }

    @Test
    fun challengeForAnotherSenderCannotOpenBrowserOrSubmit() = withFixture {
        challengeTarget = "another-sender"
        start()
        await(RevocationStep.Proof)
        assertEquals(OwnerProofNotice.Failed, revocation.state.value?.notice)
        assertEquals(emptyList<String>(), authorizationContexts)
        assertEquals(emptyList<Pair<String, String>>(), proofs)
    }

    @Test
    fun failedFreshInventoryAfterProofPreventsSubmissionWithoutBackgrounding() = withFixture {
        failInventoryAfterAuthorization = true
        start()
        await(RevocationStep.Proof)
        assertEquals(OwnerProofNotice.Failed, revocation.state.value?.notice)
        assertEquals(listOf("context-1"), authorizationContexts)
        assertEquals(emptyList<Pair<String, String>>(), proofs)
    }

    @Test
    fun expiredContextWhileWaitingForInventoryCannotSubmit() = withFixture {
        expireContextDuringInventory = true
        start()
        await(RevocationStep.Proof)
        assertEquals(OwnerProofNotice.Failed, revocation.state.value?.notice)
        assertEquals(listOf("context-1"), authorizationContexts)
        assertEquals(emptyList<Pair<String, String>>(), proofs)
    }

    @Test
    fun absentTargetAfterRejectedProofReconcilesBeforeAnotherChallenge() = withFixture {
        firstReply = RevocationReply.ProofFailed
        start()
        await(RevocationStep.Proof)
        targetPresent = false
        revocation.verify()
        await(RevocationStep.Revoked)
        assertEquals(listOf("context-1"), authorizationContexts)
        assertEquals(listOf("context-1" to "token-context-1"), proofs)
        assertEquals(listOf("old-m"), challengedCredentials)
    }

    @Test
    fun targetRemovedDuringRetryWithoutBackgroundingIsNotSubmittedAgain() = withFixture {
        start()
        await(RevocationStep.Unconfirmed)
        pauseRetryAuthorization = true
        revocation.retry(checkNotNull(revocation.state.value))
        retryAuthorizationStarted.await()
        targetPresent = false
        resumeRetryAuthorization.complete(Unit)
        await(RevocationStep.Revoked)
        assertEquals(listOf("context-1", "context-2"), authorizationContexts)
        assertEquals(listOf("context-1" to "token-context-1"), proofs)
    }

    @Test
    fun explicitVerifyReloadsAfterFailedInventoryAndSubmitsOnlyFreshProof() = withFixture {
        failInventoryAfterAuthorization = true
        start()
        await(RevocationStep.Proof)
        assertEquals(OwnerProofNotice.Failed, revocation.state.value?.notice)
        assertEquals(emptyList<Pair<String, String>>(), proofs)

        failInventoryAfterAuthorization = false
        failInventory = false
        firstReply = RevocationReply.Revoked
        revocation.verify()
        await(RevocationStep.Revoked)
        assertEquals(listOf("context-1", "context-2"), authorizationContexts)
        assertEquals(listOf("context-2" to "token-context-2"), proofs)
    }

    @Test
    fun failedInventoryBeforeRetryingRejectedProofDoesNotStartAnotherChallenge() = withFixture {
        firstReply = RevocationReply.ProofFailed
        start()
        await(RevocationStep.Proof)
        failInventory = true
        revocation.verify()
        await(RevocationStep.Proof)
        assertEquals(OwnerProofNotice.Failed, revocation.state.value?.notice)
        assertEquals(listOf("context-1"), authorizationContexts)
        assertEquals(listOf("context-1" to "token-context-1"), proofs)
        assertEquals(listOf("old-m"), challengedCredentials)
    }

    @Test
    fun retryWithPresentTargetObtainsFreshChallengeAndToken() = withFixture {
        start()
        await(RevocationStep.Unconfirmed)
        revocation.retry(checkNotNull(revocation.state.value))
        await(RevocationStep.Revoked)
        assertEquals(
            listOf("context-1" to "token-context-1", "context-2" to "token-context-2"),
            proofs
        )
        assertEquals(listOf("old-m", "old-m"), submittedCredentials)
    }

    @Test
    fun absentTargetReconcilesWithoutAnotherChallengeOrSubmission() = withFixture {
        start()
        await(RevocationStep.Unconfirmed)
        targetPresent = false
        revocation.retry(checkNotNull(revocation.state.value))
        await(RevocationStep.Revoked)
        assertEquals(listOf("context-1" to "token-context-1"), proofs)
        assertEquals(listOf("old-m"), challengedCredentials)
    }

    @Test
    fun failedInventoryReadLeavesOutcomeUnconfirmedWithoutAnotherProof() = withFixture {
        start()
        await(RevocationStep.Unconfirmed)
        failInventory = true
        revocation.retry(checkNotNull(revocation.state.value))
        await(RevocationStep.Unconfirmed)
        assertEquals(listOf("context-1" to "token-context-1"), proofs)
        assertEquals(listOf("old-m"), challengedCredentials)
    }

    @Test
    fun ownerChallengeAfterManagementRejectionUsesRenewedSnapshot() = withFixture {
        rejectOldManagement = true
        firstReply = RevocationReply.Revoked
        start()
        await(RevocationStep.Revoked)
        assertEquals(listOf("old-m", "new-m"), challengedCredentials)
        assertEquals(listOf("new-m"), submittedCredentials)
        assertEquals(listOf("new-m"), inventoryCredentialsAtSubmission)
        assertEquals(listOf("context-2" to "token-context-2"), proofs)
        assertEquals(2L, store.read().generation)
    }

    @Test
    fun failedForegroundReadDuringRetryAuthorizationPreventsSubmission() = withFixture {
        start()
        await(RevocationStep.Unconfirmed)
        pauseRetryAuthorization = true
        revocation.retry(checkNotNull(revocation.state.value))
        retryAuthorizationStarted.await()
        inventory.background()
        failInventory = true
        inventory.foreground()
        inventory.state.first { it.failed && !it.loading }
        resumeRetryAuthorization.complete(Unit)
        await(RevocationStep.Unconfirmed)
        assertEquals(listOf("context-1", "context-2"), authorizationContexts)
        assertEquals(listOf("context-1" to "token-context-1"), proofs)
    }

    @Test
    fun targetAbsentAfterRetryAuthorizationReconcilesWithoutSubmission() = withFixture {
        start()
        await(RevocationStep.Unconfirmed)
        pauseRetryAuthorization = true
        revocation.retry(checkNotNull(revocation.state.value))
        retryAuthorizationStarted.await()
        inventory.background()
        targetPresent = false
        inventory.foreground()
        inventory.state.first {
            it.canSelect &&
                it.senders?.none { sender -> sender.senderId == "target" } == true
        }
        resumeRetryAuthorization.complete(Unit)
        await(RevocationStep.Revoked)
        assertEquals(listOf("context-1", "context-2"), authorizationContexts)
        assertEquals(listOf("context-1" to "token-context-1"), proofs)
    }

    @Test
    fun pendingForegroundReadMustCompleteBeforeRetrySubmission() = withFixture {
        start()
        await(RevocationStep.Unconfirmed)
        pauseRetryAuthorization = true
        revocation.retry(checkNotNull(revocation.state.value))
        retryAuthorizationStarted.await()
        inventory.background()
        val read = CompletableDeferred<Unit>()
        inventoryReadBarrier = read
        inventory.foreground()
        inventoryReadStarted.await()
        resumeRetryAuthorization.complete(Unit)
        yield()
        assertEquals(listOf("context-1" to "token-context-1"), proofs)
        read.complete(Unit)
        await(RevocationStep.Revoked)
        assertEquals(
            listOf("context-1" to "token-context-1", "context-2" to "token-context-2"),
            proofs
        )
    }

    @Test
    fun authorizationReturnBeforeForegroundWaitsForFreshInventory() = withFixture {
        start()
        await(RevocationStep.Unconfirmed)
        pauseRetryAuthorization = true
        revocation.retry(checkNotNull(revocation.state.value))
        retryAuthorizationStarted.await()
        inventory.background()
        resumeRetryAuthorization.complete(Unit)
        yield()
        assertEquals(listOf("context-1" to "token-context-1"), proofs)
        inventory.foreground()
        await(RevocationStep.Revoked)
        assertEquals(
            listOf("context-1" to "token-context-1", "context-2" to "token-context-2"),
            proofs
        )
    }

    @Test
    fun secondManagementRejectionRequiresSessionRecoveryWithoutOwnerProof() = withFixture {
        rejectAllManagement = true
        start()
        await(RevocationStep.Proof)
        assertEquals(listOf("old-m", "new-m"), challengedCredentials)
        assertEquals(1, renewalCalls)
        assertEquals(AuthorizationState.LoginRequired, renewal.state.value)
        assertEquals(RefreshState.LoginRequired, store.read().refreshState)
        assertEquals(emptyList<String>(), authorizationContexts)
        assertEquals(emptyList<Pair<String, String>>(), proofs)
    }

    @Test
    fun exhaustedRejectionOfOlderGenerationPreservesConcurrentRenewal() = withFixture {
        rejectAllManagement = true
        pauseRenewedRejection = true
        start()
        renewedRejectionStarted.await()
        val rotated = renewal.authorize(CredentialAccess.Management, store.read().generation)
        resumeRenewedRejection.complete(Unit)
        await(RevocationStep.Proof)
        assertEquals("newer-m", rotated.identity?.management?.token)
        assertEquals(rotated.generation, store.read().generation)
        assertEquals(RefreshState.Active, store.read().refreshState)
        assertEquals(AuthorizationState.Ready, renewal.state.value)
        assertEquals(2, renewalCalls)
        assertEquals(emptyList<String>(), authorizationContexts)
        assertEquals(emptyList<Pair<String, String>>(), proofs)
    }

    @Test
    fun exhaustedRejectionDoesNotInvalidatePendingNewerRenewal() = withFixture {
        rejectAllManagement = true
        pauseRenewedRejection = true
        pauseNewerRenewal = true
        start()
        renewedRejectionStarted.await()
        val rotation = scope.async {
            renewal.authorize(CredentialAccess.Management, store.read().generation)
        }
        newerRenewalStarted.await()
        resumeRenewedRejection.complete(Unit)
        await(RevocationStep.Proof)
        assertEquals(RefreshState.Active, store.read().refreshState)
        resumeNewerRenewal.complete(Unit)
        assertEquals("newer-m", rotation.await().identity?.management?.token)
        assertEquals(AuthorizationState.Ready, renewal.state.value)
        assertEquals(2, renewalCalls)
        assertEquals(emptyList<String>(), authorizationContexts)
        assertEquals(emptyList<Pair<String, String>>(), proofs)
    }

    private fun withFixture(test: suspend Fixture.() -> Unit) = runBlocking {
        withTimeout(5_000) {
            val fixture = Fixture(CoroutineScope(coroutineContext + Job()))
            try {
                fixture.test()
            } finally {
                fixture.scope.cancel()
            }
        }
    }

    private class Fixture(val scope: CoroutineScope) {
        private val now = Instant.parse("2030-01-01T00:00:00Z")
        private val expiry = now.plusSeconds(3_600).toString()
        private fun identity(prefix: String) = SenderIdentity(
            "account",
            "sender",
            ManagementCredential("$prefix-m", expiry),
            UploadCredential("$prefix-u", expiry),
            RefreshCredential("$prefix-f", expiry)
        )

        val store = MemoryStore(IdentitySnapshot(generation = 1, identity = identity("old")))
        var renewalCalls = 0
        var pauseNewerRenewal = false
        val newerRenewalStarted = CompletableDeferred<Unit>()
        val resumeNewerRenewal = CompletableDeferred<Unit>()
        val renewal = CredentialRenewal(
            store,
            { _, operation ->
                val prefix = if (++renewalCalls == 1) "new" else "newer"
                if (pauseNewerRenewal && renewalCalls == 2) {
                    newerRenewalStarted.complete(Unit)
                    resumeNewerRenewal.await()
                }
                RenewalReply(operation.operationId, operation.attempt.toLong(), identity(prefix))
            },
            scope,
            Clock.fixed(now, ZoneOffset.UTC)
        )
        var proofNow = now
        var challengeTarget = "target"
        var failInventoryAfterAuthorization = false
        var expireContextDuringInventory = false
        var targetPresent = true
        var failInventory = false
        var rejectOldManagement = false
        var rejectAllManagement = false
        var pauseRenewedRejection = false
        val renewedRejectionStarted = CompletableDeferred<Unit>()
        val resumeRenewedRejection = CompletableDeferred<Unit>()
        var pauseRetryAuthorization = false
        var cancelAuthorization = false
        val retryAuthorizationStarted = CompletableDeferred<Unit>()
        val resumeRetryAuthorization = CompletableDeferred<Unit>()
        val authorizationContexts = mutableListOf<String>()
        var inventoryReadBarrier: CompletableDeferred<Unit>? = null
        val inventoryReadStarted = CompletableDeferred<Unit>()
        var firstReply = RevocationReply.Unconfirmed
        val challengedCredentials = mutableListOf<String>()
        val submittedCredentials = mutableListOf<String>()
        private val listedCredentials = mutableListOf<String>()
        val inventoryCredentialsAtSubmission = mutableListOf<String>()
        val proofs = mutableListOf<Pair<String, String>>()
        val inventory = AccountSenders(
            store,
            renewal,
            { identity ->
                inventoryReadBarrier?.let {
                    inventoryReadStarted.complete(Unit)
                    it.await()
                }
                if (authorizationContexts.isNotEmpty() && expireContextDuringInventory) {
                    proofNow = Instant.parse(expiry)
                }
                check(!failInventory)
                listedCredentials += identity.management.token
                listOf(
                    AccountSender("sender", "Phone"),
                    AccountSender("target", "Other phone")
                ).filter { it.senderId != "target" || targetPresent }
            },
            scope
        )
        val revocation = SenderRevocation(
            store,
            inventory,
            renewal,
            { challenge ->
                authorizationContexts += challenge.contextId
                if (cancelAuthorization) {
                    throw IdentityAuthorizationException(
                        IdentityAuthorizationFailure.Cancelled
                    )
                }
                if (pauseRetryAuthorization && authorizationContexts.size == 2) {
                    retryAuthorizationStarted.complete(Unit)
                    resumeRetryAuthorization.await()
                }
                if (failInventoryAfterAuthorization) failInventory = true
                "token-${challenge.contextId}"
            },
            { identity, target, proof ->
                check(target == "target")
                submittedCredentials += identity.management.token
                inventoryCredentialsAtSubmission += listedCredentials.last()
                proofs += proof.contextId to proof.idToken
                if (proofs.size == 1) firstReply else RevocationReply.Revoked
            },
            scope,
            ownerChallenges = { identity, target ->
                check(target == "target")
                challengedCredentials += identity.management.token
                if (rejectAllManagement ||
                    (rejectOldManagement && identity.management.token == "old-m")
                ) {
                    if (pauseRenewedRejection && identity.management.token == "new-m") {
                        renewedRejectionStarted.complete(Unit)
                        resumeRenewedRejection.await()
                    }
                    throw AccessExpiredException()
                }
                IdentityChallenge(
                    "context-${challengedCredentials.size}",
                    "client",
                    "https://id.example/discovery",
                    "https://id.example",
                    expiry,
                    "nonce",
                    purpose = IdentityPurpose.OwnerAuthentication,
                    senderId = challengeTarget
                )
            },
            now = { proofNow }
        )

        suspend fun start() {
            inventory.open()
            val available = inventory.state.first { it.canSelect }
            revocation.select(checkNotNull(inventory.select(available, "target")))
            revocation.confirm()
            revocation.verify()
        }

        suspend fun await(step: RevocationStep) {
            revocation.state.first { it?.step == step }
        }
    }

    private class MemoryStore(private var snapshot: IdentitySnapshot) : IdentityStore {
        override suspend fun read() = snapshot

        override suspend fun updateRenewal(
            expected: IdentitySnapshot,
            replacement: IdentitySnapshot,
            attempt: LoginAttempt
        ): Boolean {
            if (snapshot != expected) return false
            return attempt.commit { snapshot = replacement }
        }

        override suspend fun accept(
            expectedGeneration: Long,
            identity: SenderIdentity,
            attempt: LoginAttempt
        ): Boolean = error("Unexpected login")
    }
}
