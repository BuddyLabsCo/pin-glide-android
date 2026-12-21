package com.buddylabs.pinglide.data.storage

import com.buddylabs.pinglide.domain.forwarding.DeliveryService
import com.buddylabs.pinglide.domain.forwarding.OtpExtraction
import com.buddylabs.pinglide.domain.forwarding.SmsForwarding
import com.buddylabs.pinglide.domain.identity.AuthorizationException
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.CredentialAccess
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.RenewalFailure
import com.buddylabs.pinglide.domain.identity.RenewalServiceException
import com.buddylabs.pinglide.domain.pairing.OwnPairing
import com.buddylabs.pinglide.domain.pairing.Presence
import com.buddylabs.pinglide.domain.pairing.RemotePairing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SmsIntakeStorageTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun recoverableCredentialFailureAllowsIntakeButBlocksUploadAfterReopen() = runBlocking {
        for ((reason, refreshState) in listOf(
            RenewalFailure.CredentialExpired to RefreshState.LoginRequired,
            RenewalFailure.RecoveryRequired to RefreshState.RecoveryRequired
        )) {
            val directory = folder.newFolder()
            val protection = TestSnapshotProtection()
            val store = ProtectedIdentityStore(directory, protection)
            seed(store)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val renewal =
                    CredentialRenewal(store, { _, _ ->
                        throw RenewalServiceException(reason)
                    }, scope)
                val authorized = renewal.authorize(CredentialAccess.Management)
                val failure = runCatching {
                    renewal.authorize(CredentialAccess.Management, authorized.generation)
                }.exceptionOrNull()
                assertTrue(failure is AuthorizationException)
                val reopened = ProtectedIdentityStore(directory, protection)
                assertEquals(refreshState, reopened.read().refreshState)
                val pairing = reopened.readPairings().items.single()
                assertTrue(pairing.enabled && pairing.keyUsable)
                val recovered =
                    CredentialRenewal(reopened, { _, _ -> error("Unexpected renewal") }, scope)
                var extractions = 0
                val forwarding = forwarding(reopened, recovered) {
                    extractions++
                    null
                }
                val session = checkNotNull(forwarding.intakeSession())
                assertTrue(forwarding.canIntake(session))
                recovered.recover()
                assertEquals(
                    if (refreshState ==
                        RefreshState.LoginRequired
                    ) {
                        AuthorizationState.LoginRequired
                    } else {
                        AuthorizationState.RecoveryRequired
                    },
                    recovered.state.value
                )
                assertTrue(forwarding.canIntake(session))
                forwarding.forward("Synthetic code 482913", null, session)
                assertEquals(1, extractions)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun loggedOutAndRevokedSnapshotsStopIntakeAfterReopen() = runBlocking {
        for (revoked in listOf(false, true)) {
            val directory = folder.newFolder()
            val protection = TestSnapshotProtection()
            val store = ProtectedIdentityStore(directory, protection)
            seed(store)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val renewal =
                    CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, scope)
                if (revoked) {
                    val identity = checkNotNull(store.read().identity)
                    assertTrue(
                        runCatching {
                            renewal.rejectAccess(identity, RefreshState.RegistrationRevoked)
                        }.exceptionOrNull() is AuthorizationException
                    )
                } else {
                    renewal.logout(store).await()
                }
                val reopened = ProtectedIdentityStore(directory, protection)
                assertEquals(
                    if (revoked) RefreshState.RegistrationRevoked else RefreshState.LoggedOut,
                    reopened.read().refreshState
                )
                val recovered =
                    CredentialRenewal(reopened, { _, _ -> error("Unexpected renewal") }, scope)
                val forwarding = forwarding(reopened, recovered) { error("Unexpected extraction") }
                val session = checkNotNull(forwarding.intakeSession())
                assertFalse(forwarding.canIntake(session))
            } finally {
                scope.cancel()
            }
        }
    }

    private suspend fun seed(store: ProtectedIdentityStore) {
        assertTrue(
            store.accept(0, testSenderIdentity("account", "sender", "first"), LoginAttempt())
        )
        assertTrue(
            store.saveProvisional(
                store.readPairings(),
                OwnPairing(
                    "pairing",
                    "receiver",
                    "Office",
                    key = ByteArray(32) {
                        7
                    },
                    provisionalSessionId = "session"
                )
            )
        )
        assertTrue(
            store.reconcile(
                store.readPairings(),
                listOf(
                    RemotePairing("pairing", "receiver", "Office", Presence.Online, "")
                )
            )
        )
    }

    private fun forwarding(
        store: ProtectedIdentityStore,
        renewal: CredentialRenewal,
        extract: () -> String?
    ) = SmsForwarding(
        store,
        renewal,
        DeliveryService { _, _, _, _ -> error("Unexpected upload") },
        { _, _, _, _ -> error("Unexpected encryption") },
        { true },
        OtpExtraction { _, _ -> extract() }
    )
}
