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
    fun loginAndPair() = runBlocking {
        val runId = runId()
        val checkpoint = SmokeCheckpoint(app, runId)
        val initial = store.read()
        check(
            !checkpoint.exists() && initial.identity == null && initial.restoration == null
        ) {
            "Smoke requires a fresh Sender installation"
        }
        check(DeviceInfo(app).senderName() == "Smoke $runId")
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
        app.withDisposableSmokeReceiver(
            sender.senderId,
            retain = { checkpoint.save(it.checkpoint(), Process.myPid()) }
        ) { receiver ->
            loginResult.getOrThrow()
            check(login.state.value == LoginState.FirstDevice)
            sender.validate(Instant.now(), requireFresh = true)
            check(app.credentialRenewal.state.value == AuthorizationState.Ready)
            app.accountSenders.open()
            try {
                val inventory =
                    withTimeout(30_000) { app.accountSenders.state.first { !it.loading } }
                check(inventory.canSelect)
                check(
                    inventory.senders?.single { it.senderId == sender.senderId }?.deviceName ==
                        "Smoke $runId"
                )
            } finally {
                app.accountSenders.close()
            }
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
            check(stored.pairingId == receiver.pairingId && stored.keyUsable)
            check(SetupPreferences(app).state.completed)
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
        val saved = checkpoint.load()
        if (cleanupOnly && saved.receiver.senderId in store.read().closedSenderIds) {
            checkpoint.clear()
            return@runBlocking
        }
        try {
            app.withDisposableSmokeReceiver(
                saved.receiver.senderId,
                checkpoint = saved.receiver
            ) { receiver ->
                val delivery = receiver.connectDelivery()
                if (!cleanupOnly) {
                    check(Process.myPid() != saved.processId) { "Sender process was not restarted" }
                    check(store.read().identity?.senderId == saved.receiver.senderId)
                    check(store.readPairings().items.single().keyUsable)
                    withTimeout(30_000) {
                        do {
                            verifyTarget(runId, receiver)
                            val target = app.ownPairings.state.value.targets.single()
                            if (target.presence == Presence.Online) break
                            delay(500)
                        } while (true)
                    }
                    val outcome = app.sendHomeTestMessage(saved.receiver.pairingId)
                    check(outcome?.result == DeliveryResult.Received) {
                        "Test message was not received (${outcome?.result})"
                    }
                    check(outcome.targetAlias == alias(runId))
                    val receipt = withTimeout(15_000) { delivery.lastReceipt.first { it != null } }
                    check(receipt?.senderId == saved.receiver.senderId)
                    check(!receipt.messageId.isBlank())
                }
            }
        } finally {
            if (app.credentialRenewal.state.value == AuthorizationState.RegistrationClosed) {
                checkpoint.clear()
            }
        }
        check(app.credentialRenewal.state.value == AuthorizationState.RegistrationClosed)
        check(store.read().closedSenderIds.contains(saved.receiver.senderId))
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

    private fun alias(runId: String) = "Smoke $runId"
}
