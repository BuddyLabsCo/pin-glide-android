package com.buddylabs.pinglide.ui.pairing

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationException
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationFailure
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import com.buddylabs.pinglide.domain.identity.IdentityStorageException
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.OwnerProof
import com.buddylabs.pinglide.domain.identity.RecoveryBinding
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.SenderRestoration
import com.buddylabs.pinglide.domain.identity.UploadCredential
import com.buddylabs.pinglide.domain.pairing.OwnPairing
import com.buddylabs.pinglide.domain.pairing.OwnPairings
import com.buddylabs.pinglide.domain.pairing.PairingActivation
import com.buddylabs.pinglide.domain.pairing.PairingConnection
import com.buddylabs.pinglide.domain.pairing.PairingEntry
import com.buddylabs.pinglide.domain.pairing.PairingEntryException
import com.buddylabs.pinglide.domain.pairing.PairingEntryProblem
import com.buddylabs.pinglide.domain.pairing.PairingEvent
import com.buddylabs.pinglide.domain.pairing.PairingFailure
import com.buddylabs.pinglide.domain.pairing.PairingHandshake
import com.buddylabs.pinglide.domain.pairing.PairingQr
import com.buddylabs.pinglide.domain.pairing.PairingServiceException
import com.buddylabs.pinglide.domain.pairing.PairingSession
import com.buddylabs.pinglide.domain.pairing.PairingSessionService
import com.buddylabs.pinglide.domain.pairing.PairingStore
import com.buddylabs.pinglide.domain.pairing.Presence
import com.buddylabs.pinglide.domain.pairing.ReceiverRecovery
import com.buddylabs.pinglide.domain.pairing.ReceiverRecoveryService
import com.buddylabs.pinglide.domain.pairing.RemotePairing
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.domain.settings.SetupProgress
import com.buddylabs.pinglide.domain.settings.SetupState
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.components.assertSingleNativeToast
import com.buddylabs.pinglide.ui.components.captureSettledUiEvidence
import com.buddylabs.pinglide.ui.home.HomePairingStore
import com.buddylabs.pinglide.ui.home.HomeViewModel
import com.buddylabs.pinglide.ui.home.restorationChallenge
import com.buddylabs.pinglide.ui.navigation.AcceptedNavigation
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PairingRecoveryNavigationTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun authorizedOnboardingRetriesSnapshotReadWithoutAnotherLogin() =
        withFixture(Fixture(failReadAfterRestoration = true)) { fixture ->
            startConsent(fixture)
            fixture.expire()
            compose.onNodeWithText("配对尚未建立。重新登录后，从扫描二维码重新开始。").assertIsDisplayed()
            compose.onNodeWithText("重新登录").performClick()
            compose.onNodeWithText("暂时无法检查配对设备，请重试。").assertIsDisplayed()
            captureSettledUiEvidence("239-recovery-retry.png", compose.onRoot())
            compose.onNodeWithText("重新检查").performClick()
            compose.onNodeWithTag("pairing-scanner").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(1, fixture.readFailures)
                assertEquals(1, fixture.logins)
            }
        }

    @Test
    fun restoredFifthTargetPreventsStandaloneScannerFromOpening() =
        withFixture(Fixture(fullAfterRestoration = true)) { fixture ->
            startConsent(fixture)
            fixture.expire()
            compose.onNodeWithText("需要重新登录").assertIsDisplayed()
            compose.assertSingleNativeToast("最多可配对五台目标设备，请先移除一台。") {
                compose.onNodeWithText("重新登录").performClick()
            }
            compose.onNodeWithText("已满5台").assertIsDisplayed()
            compose.onNodeWithTag("pairing-scanner").assertDoesNotExist()
            compose.runOnIdle { assertEquals(5, fixture.home.state.value.targets.size) }
        }

    @Test
    fun onboardingChecksUncertainActivationAndDisplaysEstablishedPairing() =
        verifyActivationRecovery(activationCommitted = true)

    @Test
    fun onboardingChecksUncertainActivationAndScansFreshWhenUnfinished() =
        verifyActivationRecovery(activationCommitted = false)

    private fun verifyActivationRecovery(activationCommitted: Boolean) =
        withFixture(Fixture(activationCommitted = activationCommitted)) { fixture ->
            startConsent(fixture)
            compose.onNodeWithText("确认并建立密钥").performClick()
            compose.onNodeWithText("重新登录后，检查当前配对结果。").assertIsDisplayed()
            compose.onNodeWithText("配对尚未建立。重新登录后，从扫描二维码重新开始。")
                .assertDoesNotExist()
            captureSettledUiEvidence("239-onboarding-uncertain.png", compose.onRoot())
            compose.onNodeWithText("重新登录").performClick()
            if (activationCommitted) {
                compose.onNodeWithText("配对完成").assertIsDisplayed()
                compose.onNodeWithTag("pairing-scanner").assertDoesNotExist()
            } else {
                compose.onNodeWithTag("pairing-scanner").assertIsDisplayed()
                compose.onNodeWithText("配对完成").assertDoesNotExist()
            }
            compose.runOnIdle { assertEquals(1, fixture.confirmations) }
        }

    @Test
    fun successfulReceiverRecoveryOpensFreshScanner() = verifyRecovery(RecoveryResult.Success)

    @Test
    fun expiredReceiverRecoveryOffersRescan() = verifyRecovery(RecoveryResult.Expired)

    @Test
    fun mismatchedReceiverRecoveryOffersRescan() = verifyRecovery(RecoveryResult.Mismatch)

    @Test
    fun cancelledReceiverRecoveryOffersRescan() = verifyRecovery(RecoveryResult.Cancelled)

    @Test
    fun rejectedReceiverRecoveryOffersRescan() = verifyRecovery(RecoveryResult.Rejected)

    private fun verifyRecovery(result: RecoveryResult) =
        withFixture(Fixture(recoveryResult = result)) { fixture ->
            compose.onNodeWithText("恢复接收设备").performClick()
            compose.onNodeWithTag("pairing-scanner").assertIsDisplayed()
            compose.runOnIdle { fixture.pairing.scan("recovery-session", "Office") }
            compose.onNodeWithText("确认并验证账户").assertIsDisplayed()
            compose.runOnIdle { assertEquals(0, fixture.recoveryClaims) }
            compose.onNodeWithText("确认并验证账户").performClick()
            if (result != RecoveryResult.Success) {
                compose.onNodeWithText("配对未完成").assertIsDisplayed()
                compose.onNodeWithText("重新扫描").performClick()
            }
            compose.onNodeWithTag("pairing-scanner").assertIsDisplayed()
            compose.runOnIdle {
                val claims = when (result) {
                    RecoveryResult.Success, RecoveryResult.Rejected -> 1
                    else -> 0
                }
                assertEquals(claims, fixture.recoveryClaims)
                val reports = if (result == RecoveryResult.Success) 1 else 0
                assertEquals(reports, fixture.recoveryReports)
            }
        }

    private enum class RecoveryResult { Success, Expired, Mismatch, Cancelled, Rejected }

    private fun startConsent(fixture: Fixture) {
        val addLabel = if (fixture.fullAfterRestoration) "添加设备" else "扫描二维码"
        compose.onNodeWithText(addLabel).performClick()
        compose.onNodeWithTag("pairing-scanner").assertIsDisplayed()
        compose.runOnIdle { fixture.pairing.scan("session", "Office") }
        compose.onNodeWithText("确认配对").assertIsDisplayed()
    }

    private fun withFixture(fixture: Fixture, verify: (Fixture) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.grantRuntimePermission(
            instrumentation.targetContext.packageName,
            Manifest.permission.CAMERA
        )
        compose.activityRule.scenario.onActivity { it.enableEdgeToEdge() }
        try {
            compose.setContent {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides compose.activity
                ) {
                    LocalizedContent(AppLanguage.SimplifiedChinese) {
                        PinGlideTheme {
                            AcceptedNavigation(
                                fixture.progress, true, { true }, LoginState.FirstDevice,
                                fixture.home, fixture.pairing, onRestoreSms = {},
                                onBackground = {}, onNewRegistration = {}, settings = {},
                                setup = { error("Unexpected setup") }
                            )
                        }
                    }
                }
            }
            compose.waitUntil(5_000) { fixture.home.state.value.listed }
            verify(fixture)
        } finally {
            fixture.pairing.viewModelScope.cancel()
            fixture.home.viewModelScope.cancel()
            fixture.scope.cancel()
        }
    }

    private class Fixture(
        val fullAfterRestoration: Boolean = false,
        private var failReadAfterRestoration: Boolean = false,
        private val activationCommitted: Boolean? = null,
        private val recoveryResult: RecoveryResult? = null
    ) {
        val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        private val now = Instant.now()
        private val expiry = now.plusSeconds(3600).toString()
        private val targets = if (fullAfterRestoration) {
            (1..4).map { remote("pairing-$it", "receiver-$it", "Device $it") }
        } else {
            emptyList()
        }
        private val store = HomePairingStore(targets, expiry)
        private val renewal =
            CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, scope)
        var logins = 0
            private set
        var confirmations = 0
            private set
        var readFailures = 0
            private set
        private val initial = PairingSession(
            "session", "receiver", "sender", "pairing", "new_receiver",
            "awaiting_confirmation", now.plusSeconds(240), false, false
        )
        private val active = PairingSession(
            "session", "receiver", "sender", "pairing", "new_receiver",
            "credential_ready", initial.expiresAt, true, true
        )
        private val pairings = OwnPairings(store, {
            when {
                logins > 0 && fullAfterRestoration ->
                    targets +
                        remote("fifth", "receiver-5", "Device 5")

                logins > 0 && activationCommitted == true && confirmations > 0 ->
                    listOf(remote("pairing", "receiver", "Office"))

                else -> targets
            }
        }, renewal, scope)
        private val entryStore = object : PairingStore by store {
            override suspend fun readPairings() = store.readPairings().also {
                if (failReadAfterRestoration && logins > 0 &&
                    pairings.state.value.generation == it.authority.generation
                ) {
                    failReadAfterRestoration = false
                    readFailures++
                    throw IdentityStorageException()
                }
            }
        }
        val home = HomeViewModel(
            pairings,
            SenderRestoration(
                store,
                { "test-id-token" },
                { _, _, _, authorize ->
                    authorize(restorationChallenge())
                    logins++
                    SenderIdentity(
                        "account",
                        "sender",
                        ManagementCredential("m-$logins", expiry),
                        UploadCredential("u-$logins", expiry),
                        RefreshCredential("f-$logins", expiry)
                    )
                },
                renewal,
                { "Phone" }
            )
        ) { null }
        val progress = if (fullAfterRestoration) {
            HomeSetup
        } else {
            object : SetupProgress by HomeSetup {
                override var state =
                    SetupState(started = true, smsCompleted = true, batteryAcknowledged = true)
                override fun complete() {
                    state = state.copy(completed = true)
                }
            }
        }
        var recoveryClaims = 0
            private set
        var recoveryReports = 0
            private set
        private val sessions = object : PairingSessionService, ReceiverRecoveryService {
            override suspend fun challenge(identity: SenderIdentity, binding: RecoveryBinding) =
                IdentityChallenge(
                    "owner-context", "client", "https://id.invalid/discovery", "https://id.invalid",
                    if (recoveryResult == RecoveryResult.Expired) {
                        Instant.EPOCH.toString()
                    } else {
                        initial.expiresAt.toString()
                    },
                    "nonce", IdentityPurpose.OwnerAuthentication, binding.senderId,
                    if (recoveryResult == RecoveryResult.Mismatch) {
                        binding.copy(receiverId = "other")
                    } else {
                        binding
                    }
                )

            override suspend fun authorizeRecovery(
                token: String,
                sessionId: String,
                proof: OwnerProof
            ): PairingSession {
                recoveryClaims++
                if (recoveryResult == RecoveryResult.Rejected) {
                    throw PairingEntryException(PairingEntryProblem.Unavailable)
                }
                return PairingSession(
                    sessionId, "receiver", "sender", null, "recover_receiver",
                    "awaiting_confirmation", initial.expiresAt, false, false
                )
            }

            override suspend fun completeRecovery(
                token: String,
                sessionId: String,
                keyAvailable: Boolean
            ): PairingSession {
                recoveryReports++
                assertTrue(!keyAvailable)
                return PairingSession(
                    sessionId, "receiver", "sender", null, "recover_receiver",
                    "credential_ready", initial.expiresAt, true, true
                )
            }

            override suspend fun authorize(token: String, sessionId: String) = initial
            override suspend fun cancel(token: String, sessionId: String) = Unit
            override fun watch(token: String, sessionId: String) = when {
                recoveryResult != null -> flow {
                    emit(
                        PairingSession(
                            sessionId, "receiver", "sender", null, "recover_receiver",
                            "awaiting_confirmation", initial.expiresAt, false, false
                        )
                    )
                    awaitCancellation()
                }

                confirmations == 0 -> emptyFlow()

                activationCommitted == true -> flowOf(active)

                else -> flowOf(
                    PairingSession(
                        "session", "receiver", "sender", "pairing", "new_receiver",
                        "awaiting_confirmation", initial.expiresAt, false, true
                    )
                )
            }
            override fun connect(token: String, sessionId: String) = object : PairingConnection {
                override val events =
                    flowOf(PairingEvent.State(initial), PairingEvent.Relay(byteArrayOf(1)))
                override fun send(payload: ByteArray) = Unit
                override fun close() = Unit
            }
            override suspend fun complete(token: String, sessionId: String): PairingSession {
                confirmations++
                throw PairingServiceException(PairingFailure.LoginRequired)
            }
        }
        val pairing = PairingEntryViewModel(
            { entryScope ->
                PairingEntry(
                    entryStore,
                    pairings,
                    sessions,
                    { PairingQr(it, "receiver", ByteArray(65), ByteArray(32)) },
                    renewal,
                    entryScope,
                    activation = PairingActivation(
                        store,
                        pairings,
                        sessions,
                        {
                            object : PairingHandshake {
                                override val init = byteArrayOf(1)
                                override val messageKey = ByteArray(32) { 7 }
                                override fun confirm(payload: ByteArray) = byteArrayOf(2)
                                override fun close() = Unit
                            }
                        },
                        renewal
                    ),
                    recovery = recoveryResult?.let {
                        ReceiverRecovery(entryStore, sessions, sessions, renewal, {
                            if (recoveryResult == RecoveryResult.Cancelled) {
                                throw IdentityAuthorizationException(
                                    IdentityAuthorizationFailure.Cancelled
                                )
                            }
                            "signed-owner-token"
                        })
                    }
                )
            },
            { null }
        )
        init {
            if (fullAfterRestoration) {
                runBlocking {
                    assertTrue(
                        store.saveProvisional(
                            store.readPairings(),
                            OwnPairing(
                                "fifth",
                                "receiver-5",
                                "Device 5",
                                key = ByteArray(32),
                                provisionalSessionId = "other-session"
                            )
                        )
                    )
                }
            }
        }

        fun expire() = runBlocking {
            runCatching {
                renewal.rejectAccess(
                    checkNotNull(store.read().identity),
                    RefreshState.LoginRequired
                )
            }
            Unit
        }

        private fun remote(id: String, receiver: String, alias: String) =
            RemotePairing(id, receiver, alias, Presence.Online, now.toString())
    }
}
