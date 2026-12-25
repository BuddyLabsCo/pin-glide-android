package com.buddylabs.pinglide.smoke

import android.os.Process
import android.util.Log
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.BuildConfig
import com.buddylabs.pinglide.app.TestPinGlideApplication
import com.buddylabs.pinglide.data.service.MessageDeliveryService
import com.buddylabs.pinglide.data.service.serviceHttpClient
import com.buddylabs.pinglide.data.storage.ProtectedIdentityStore
import com.buddylabs.pinglide.data.storage.SetupPreferences
import com.buddylabs.pinglide.domain.forwarding.SmsForwarding
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.pairing.Presence
import com.buddylabs.pinglide.domain.pairing.validPairingAlias
import com.buddylabs.pinglide.platform.DeviceInfo
import com.buddylabs.pinglide.platform.permissions.SetupPermissions
import java.io.File
import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Invoked in separate instrumentation processes by the successfulSenderSmoke Gradle task. */
class SuccessfulSenderSmokeTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        as TestPinGlideApplication
    private val store = ProtectedIdentityStore(app)
    private val ui = SmokeSenderUi(compose, app)

    @Test
    fun maximumLengthRunIdProducesValidDistinctPairingAlias() {
        val runId = "a".repeat(30)
        val targetAlias = alias(runId)
        check(validPairingAlias(targetAlias, emptyList()))
        check(targetAlias.endsWith(runId) && targetAlias != senderName(runId))
    }

    @Test
    fun loginAndPair() = runBlocking {
        val runId = runId()
        smokePhase { loginAndPairRun(runId) }
    }

    private suspend fun loginAndPairRun(runId: String) {
        val checkpoint = SmokeCheckpoint(app, runId)
        val initial = store.read()
        check(
            !checkpoint.exists() && initial.identity == null && initial.restoration == null
        ) {
            "Smoke requires a fresh Sender installation"
        }
        check(DeviceInfo(app).senderName() == senderName(runId))
        checkpoint.save(RestartCheckpoint(Process.myPid()))
        // Recovery stops the Activity's login before checking the run checkpoint for a Sender.
        loginAndPair(runId, checkpoint)
    }

    private suspend fun loginAndPair(runId: String, checkpoint: SmokeCheckpoint) {
        ui.launch()
        ui.advanceToLogin()
        Log.i("SenderSmoke", "Login started")
        val loginState = ui.loginState()
        val sender = try {
            app.withSmokeSignIn(null) {
                ui.signIn()
                val waiting = setOf(LoginState.Entry, LoginState.Restoring, LoginState.Loading)
                val terminal = withTimeout(80_000) { loginState.first { it !in waiting } }
                check(terminal == LoginState.FirstDevice) { "Sender did not complete login" }
                val accepted = checkNotNull(store.read().identity)
                checkpoint.save(RestartCheckpoint(Process.myPid(), accepted.senderId))
                ui.awaitFirstDevice()
                accepted
            }
        } catch (failure: Throwable) {
            Log.i("SenderSmokeService", "Login ${loginState.value.name}")
            throw failure
        }
        val processId = Process.myPid()
        sender.validate(Instant.now(), requireFresh = true)
        check(app.credentialRenewal.state.value == AuthorizationState.Ready)
        Log.i("SenderSmoke", "Login established")
        app.accountSenders.open()
        try {
            val inventory = withTimeout(30_000) { app.accountSenders.state.first { !it.loading } }
            check(inventory.canSelect)
            check(
                inventory.senders?.single { it.senderId == sender.senderId }?.deviceName ==
                    senderName(runId)
            )
        } finally {
            app.accountSenders.close()
        }
        app.withSmokeTeardown { teardown ->
            Log.i("SenderSmoke", "Pairing started")
            teardown.run(
                sender.senderId,
                retainOnSuccess = true,
                onCheckpoint = {
                    checkpoint.save(RestartCheckpoint(processId, sender.senderId, it))
                }
            ) { receiver ->
                receiver.pairThroughUi { qr -> ui.pair(runId, qr, alias(runId)) }
                verifyTarget(runId, receiver)
                val stored = store.readPairings().items.single()
                receiver.checkpoint().verifyKey(stored)
                check(SetupPreferences(app).state.completed)
                Log.i("SenderSmoke", "Pairing activated")
            }
        }
    }

    @Test
    fun restoreDeliverAndTeardown() = runBlocking {
        val runId = runId()
        smokePhase { restoreDeliverAndTeardown(runId) }
    }

    private suspend fun restoreDeliverAndTeardown(runId: String) {
        val checkpoint = SmokeCheckpoint(app, runId)
        val cleanupOnly =
            InstrumentationRegistry.getArguments().getString("smokeCleanupOnly") == "true"
        if (cleanupOnly && !checkpoint.exists()) {
            check(store.read().identity == null) { "Smoke cleanup checkpoint is missing" }
            Log.i("SenderSmoke", "Cleanup verified ${smokeInvocation()}")
            return
        }
        if (cleanupOnly) {
            cleanup(checkpoint)
            return
        }
        Log.i("SenderSmoke", "Restore started")
        withSmokeFailureCleanup({ cleanupAfterFailure(checkpoint) }) {
            val saved = checkpoint.load()
            val senderId = checkNotNull(saved.senderId)
            val savedReceiver = checkNotNull(saved.receiver)
            app.withSmokeTeardown { teardown ->
                teardown.run(senderId, savedReceiver) { receiver ->
                    receiver.connectDelivery()
                    check(Process.myPid() != saved.processId) { "Sender process was not restarted" }
                    check(store.read().identity?.senderId == senderId)
                    withTimeout(30_000) {
                        do {
                            verifyTarget(runId, receiver)
                            val target = app.ownPairings.state.value.targets.single()
                            if (target.presence == Presence.Online) break
                            delay(500)
                        } while (true)
                    }
                    savedReceiver.verifyKey(store.readPairings().items.single())
                    Log.i("SenderSmoke", "Target restored")
                    verifySystemSms(
                        runId,
                        checkNotNull(savedReceiver.activatedPairingId),
                        receiver.receiverId
                    )
                    Log.i("SenderSmoke", "Teardown started")
                }
            }
            check(app.credentialRenewal.state.value == AuthorizationState.RegistrationClosed)
            check(store.read().closedSenderIds.contains(senderId))
            checkpoint.clear()
            Log.i("SenderSmoke", "Teardown verified ${smokeInvocation()}")
        }
    }

    private suspend fun verifySystemSms(runId: String, pairingId: String, receiverId: String) {
        val ready = File(app.cacheDir, "sender-smoke-sms-ready")
        val push =
            SmokeSmsPush("Pin Glide smoke $runId", pairingId = pairingId, receiverId = receiverId)
        val client = serviceHttpClient(BuildConfig.DEBUG)
        val forwarding = SmsForwarding(
            store,
            app.credentialRenewal,
            push.observe(MessageDeliveryService(BuildConfig.SERVICE_URL, client)),
            push::encrypt,
            permitted = { SetupPermissions(app).smsGranted }
        )
        app.forwardingOverride = { forwarding }
        try {
            check(ready.createNewFile())
            withTimeout(60_000) {
                push.requireReceived { Log.i("SenderSmokeService", "Delivery $it") }
            }
            Log.i("SenderSmoke", "System SMS push verified")
        } finally {
            app.forwardingOverride = null
            ready.delete()
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
        }
    }

    private suspend fun cleanup(checkpoint: SmokeCheckpoint) {
        Log.i("SenderSmoke", "Cleanup started")
        val saved = checkpoint.load()
        app.withSmokeTeardown { teardown ->
            recoverSmokeRun(saved, store::read, teardown::cleanupOnly)
        }
        checkpoint.clear()
        Log.i("SenderSmoke", "Cleanup verified ${smokeInvocation()}")
    }

    private suspend fun cleanupAfterFailure(checkpoint: SmokeCheckpoint) {
        recordSmokeFailureSurface()
        cleanup(checkpoint)
    }

    @Suppress("SwallowedException")
    private suspend fun smokePhase(action: suspend () -> Unit) {
        Log.i("SenderSmoke", "Invocation started ${checkNotNull(smokeInvocation())}")
        try {
            action()
        } catch (failure: Throwable) {
            recordSmokeFailureSurface()
            Log.i("SenderSmoke", "Smoke phase failed")
            // External exceptions may carry response content or browser transaction details.
            throw AssertionError("Smoke phase failed").apply { stackTrace = failure.stackTrace }
        }
    }

    private suspend fun verifyTarget(runId: String, receiver: DisposableReceiver) {
        app.ownPairings.synchronize()
        val state = app.ownPairings.state.value
        check(state.listed && !state.failed && state.owner?.second == receiver.senderId)
        val target = state.targets.single()
        check(target.pairingId == receiver.pairingId && target.alias == alias(runId))
        check(target.enabled && target.keyUsable)
    }

    private fun runId(): String {
        val runId = InstrumentationRegistry.getArguments().getString("smokeRunId")
        assumeTrue("Requires the explicit development smoke runner", runId != null)
        check(BuildConfig.DEBUG && BuildConfig.SERVICE_URL.startsWith("https://"))
        return checkNotNull(runId).also { check(it.matches(Regex("[a-z0-9]{12,30}"))) }
    }

    private fun senderName(runId: String) = "Smoke Sender $runId"

    private fun alias(runId: String) = "Target $runId"
}
