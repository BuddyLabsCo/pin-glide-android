package com.buddylabs.pinglide.domain.identity

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class SenderRevocationTest {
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
        assertEquals(listOf("context-2" to "token-context-2"), proofs)
        assertEquals(2L, store.read().generation)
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
        private val renewal = CredentialRenewal(
            store,
            { _, operation ->
                RenewalReply(operation.operationId, operation.attempt.toLong(), identity("new"))
            },
            scope,
            Clock.fixed(now, ZoneOffset.UTC)
        )
        var targetPresent = true
        var failInventory = false
        var rejectOldManagement = false
        var firstReply = RevocationReply.Unconfirmed
        val challengedCredentials = mutableListOf<String>()
        val submittedCredentials = mutableListOf<String>()
        val proofs = mutableListOf<Pair<String, String>>()
        private val inventory = AccountSenders(
            store,
            renewal,
            {
                check(!failInventory)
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
            { challenge -> "token-${challenge.contextId}" },
            { identity, target, proof ->
                check(target == "target")
                submittedCredentials += identity.management.token
                proofs += proof.contextId to proof.idToken
                if (proofs.size == 1) firstReply else RevocationReply.Revoked
            },
            scope,
            ownerChallenges = { identity, target ->
                check(target == "target")
                challengedCredentials += identity.management.token
                if (rejectOldManagement && identity.management.token == "old-m") {
                    throw AccessExpiredException()
                }
                IdentityChallenge(
                    "context-${challengedCredentials.size}",
                    "client",
                    "https://id.example/discovery",
                    "https://id.example",
                    expiry,
                    "nonce",
                    fresh = true
                )
            }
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
