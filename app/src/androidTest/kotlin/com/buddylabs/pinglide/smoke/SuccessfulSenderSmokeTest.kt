package com.buddylabs.pinglide.smoke

import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.BuildConfig
import com.buddylabs.pinglide.app.PinGlideApplication
import com.buddylabs.pinglide.data.storage.ProtectedIdentityStore
import com.buddylabs.pinglide.data.storage.SetupPreferences
import com.buddylabs.pinglide.domain.forwarding.DeliveryResult
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.pairing.PairingHost
import com.buddylabs.pinglide.domain.pairing.Presence
import com.buddylabs.pinglide.domain.pairing.validPairingAlias
import com.buddylabs.pinglide.platform.DeviceInfo
import java.time.Instant
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Invoked in two separate instrumentation processes by scripts/quality/successful-sender-smoke.sh. */
class SuccessfulSenderSmokeTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        as PinGlideApplication
    private val store = ProtectedIdentityStore(app)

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
        val checkpoint = SmokeCheckpoint(app, runId)
        val initial = store.read()
        check(
            !checkpoint.exists() && initial.identity == null && initial.restoration == null
        ) {
            "Smoke requires a fresh Sender installation"
        }
        check(DeviceInfo(app).senderName() == senderName(runId))
        checkpoint.save(RestartCheckpoint(Process.myPid()))
        withSmokeFailureCleanup({ cleanup(checkpoint) }) {
            loginAndPair(runId, checkpoint)
        }
    }

    private suspend fun loginAndPair(runId: String, checkpoint: SmokeCheckpoint) {
        SetupPreferences(app).apply {
            start()
            completeSmsPrerequisite()
            acknowledgeBattery()
        }
        val login = app.explicitLogin()
        login.restore()
        val loginResult = runCatching { app.withSmokeSignIn(null) { login.login() } }
        val sender = store.read().identity ?: run {
            loginResult.getOrThrow()
            error("Smoke login did not establish identity (${login.state.value})")
        }
        val processId = Process.myPid()
        checkpoint.save(RestartCheckpoint(processId, sender.senderId))
        loginResult.getOrThrow()
        check(login.state.value == LoginState.FirstDevice)
        sender.validate(Instant.now(), requireFresh = true)
        check(app.credentialRenewal.state.value == AuthorizationState.Ready)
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
            teardown.run(
                sender.senderId,
                retainOnSuccess = true,
                onCheckpoint = {
                    checkpoint.save(RestartCheckpoint(processId, sender.senderId, it))
                }
            ) { receiver ->
                coroutineScope {
                    val entry = app.pairingEntry(this)
                    try {
                        receiver.pairWith(entry, alias(runId), PairingHost.Onboarding)
                    } finally {
                        entry.leave()
                    }
                }
                verifyTarget(runId, receiver)
                val stored = store.readPairings().items.single()
                receiver.checkpoint().verifyKey(stored)
                check(SetupPreferences(app).state.completed)
            }
        }
    }

    @Test
    fun restoreDeliverAndTeardown() = runBlocking {
        val runId = runId()
        val checkpoint = SmokeCheckpoint(app, runId)
        val cleanupOnly =
            InstrumentationRegistry.getArguments().getString("smokeCleanupOnly") == "true"
        if (cleanupOnly && !checkpoint.exists()) {
            check(store.read().identity == null) { "Smoke cleanup checkpoint is missing" }
            return@runBlocking
        }
        if (cleanupOnly) {
            cleanup(checkpoint)
            return@runBlocking
        }
        withSmokeFailureCleanup({ cleanup(checkpoint) }) {
            val saved = checkpoint.load()
            val senderId = checkNotNull(saved.senderId)
            val savedReceiver = checkNotNull(saved.receiver)
            app.withSmokeTeardown { teardown ->
                teardown.run(senderId, savedReceiver) { receiver ->
                    val delivery = receiver.connectDelivery()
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
                    val outcome = app.sendHomeTestMessage(
                        checkNotNull(savedReceiver.activatedPairingId)
                    )
                    check(outcome?.result == DeliveryResult.Received) {
                        "Test message was not received (${outcome?.result})"
                    }
                    check(outcome.targetAlias == alias(runId))
                    val receipt = withTimeout(15_000) { delivery.lastReceipt.first { it != null } }
                    check(receipt?.senderId == senderId)
                    check(!receipt.messageId.isBlank())
                }
            }
            check(app.credentialRenewal.state.value == AuthorizationState.RegistrationClosed)
            check(store.read().closedSenderIds.contains(senderId))
            checkpoint.clear()
        }
    }

    private suspend fun cleanup(checkpoint: SmokeCheckpoint) {
        val saved = checkpoint.load()
        app.withSmokeTeardown { teardown ->
            recoverSmokeRun(saved, store::read, teardown::cleanupOnly)
        }
        checkpoint.clear()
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
