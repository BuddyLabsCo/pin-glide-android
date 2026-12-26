package com.buddylabs.pinglide.platform.sms

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.Telephony
import android.service.notification.StatusBarNotification
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.app.TestPinGlideApplication
import com.buddylabs.pinglide.data.storage.InstallationPreferences
import com.buddylabs.pinglide.domain.forwarding.DeliveryAttempt
import com.buddylabs.pinglide.domain.forwarding.DeliveryItem
import com.buddylabs.pinglide.domain.forwarding.DeliveryService
import com.buddylabs.pinglide.domain.forwarding.MessageStore
import com.buddylabs.pinglide.domain.forwarding.SmsForwarding
import com.buddylabs.pinglide.domain.forwarding.decryptDelivery
import com.buddylabs.pinglide.domain.forwarding.messageIdentity
import com.buddylabs.pinglide.domain.identity.AuthorizationException
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.RestorationState
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.platform.crypto.encryptMessage
import com.buddylabs.pinglide.ui.components.captureUiEvidence
import com.buddylabs.pinglide.ui.components.runUiTestShell
import com.buddylabs.pinglide.ui.components.uiEvidenceEnabled
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SmsForwardingLifecycleTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val app = context.applicationContext as TestPinGlideApplication
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val serviceIntent = Intent(context, SmsForwardingService::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clock = Clock.fixed(Instant.parse("2026-12-21T04:00:00Z"), ZoneOffset.UTC)
    private val store = MessageStore(messageIdentity(clock.instant()))
    private val renewal =
        CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, scope, clock)
    private val starts = Channel<Intent>(Channel.UNLIMITED)
    private val forwardingReads = Channel<Unit>(Channel.UNLIMITED)
    private val uploads = Channel<PendingUpload>(Channel.UNLIMITED)
    private val foregroundStops = Channel<Int>(Channel.UNLIMITED)
    private val forwarding = SmsForwarding(
        store,
        renewal,
        DeliveryService { _, messageId, items, canSubmit ->
            val pending = PendingUpload(messageId, items, canSubmit())
            uploads.send(pending)
            pending.release.await()
            pending.returned.complete(Unit)
            DeliveryAttempt.Uncertain
        },
        ::encryptMessage,
        { true }
    )
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private var registered = false

    // A private test broadcast supplies synthetic PDUs without sending protected telephony broadcasts.
    private val receiver = object : IncomingSmsReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            super.onReceive(
                object : ContextWrapper(context) {
                    override fun checkSelfPermission(permission: String): Int =
                        if (permission == Manifest.permission.RECEIVE_SMS) {
                            PackageManager.PERMISSION_GRANTED
                        } else {
                            super.checkSelfPermission(permission)
                        }

                    override fun startForegroundService(service: Intent): ComponentName? {
                        check(starts.trySend(Intent(service)).isSuccess)
                        return service.component
                    }
                },
                Intent(intent).setAction(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
            )
        }
    }

    @Before
    fun setUp() {
        store.items = listOf(
            store.items[0],
            store.items[1].copy(enabled = false),
            store.items[1].copy(pairingId = "missing-key", receiverId = "receiver-2", key = null)
        )
        app.forwardingOverride = {
            forwardingReads.trySend(Unit)
            forwarding
        }
        app.foregroundStopObserver = { flags ->
            check(foregroundStops.trySend(flags).isSuccess)
        }
        scenario = ActivityScenario.launch(ComponentActivity::class.java)
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(TEST_SMS_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        registered = true
    }

    @After
    fun tearDown() = runBlocking {
        try {
            if (registered) context.unregisterReceiver(receiver)
            context.stopService(serviceIntent)
            awaitStopped()
            instrumentation.waitForIdleSync()
        } finally {
            app.foregroundStopObserver = null
            app.forwardingOverride = null
            scenario?.close()
            scope.cancel()
        }
    }

    @Test
    fun overlappingBroadcastsRetainForegroundNotificationWhenFirstFinishesFirst() =
        assertOverlappingBroadcasts(firstFinishesFirst = true)

    @Test
    fun overlappingBroadcastsRetainForegroundNotificationWhenSecondFinishesFirst() =
        assertOverlappingBroadcasts(firstFinishesFirst = false)

    private fun assertOverlappingBroadcasts(firstFinishesFirst: Boolean) = runBlocking {
        val firstBody = "Synthetic first SMS"
        val secondBody = "Synthetic second SMS"
        start(capture(firstBody))
        val first = withTimeout(10_000) { uploads.receive() }
        assertForeground()

        start(capture(secondBody))
        val second = withTimeout(10_000) { uploads.receive() }
        assertForeground()

        val submissions = listOf(first, second)
        val selected = submissions.map { upload ->
            assertTrue(upload.authorized)
            upload.items.single()
        }
        assertEquals(listOf("pairing-0", "pairing-0"), selected.map { it.pairingId })
        assertEquals(listOf("receiver-0", "receiver-0"), selected.map { it.receiverId })
        assertNotEquals(first.messageId, second.messageId)
        assertNotEquals(selected[0].encrypted.nonce, selected[1].encrypted.nonce)
        val payloads = selected.map { item ->
            decryptDelivery(item.encrypted, checkNotNull(store.items[0].key))
        }
        assertEquals(
            listOf(firstBody, secondBody),
            payloads.map {
                it.getValue("smsText").jsonPrimitive.content
            }
        )
        assertEquals(
            List(2) {
                "2026-12-21T04:00:00Z"
            },
            payloads.map { it.getValue("receivedAt").jsonPrimitive.content }
        )

        val completionOrder = if (firstFinishesFirst) submissions else submissions.reversed()
        finish(completionOrder[0])
        assertForeground()
        finish(completionOrder[1])
        awaitForegroundRemoval()
        assertEquals(listOf(4L, 2L, 2L), store.items.map { it.encryptions })
        assertTrue(uploads.tryReceive().isFailure)
    }

    private suspend fun expireSession() {
        val identity = checkNotNull(store.read().identity)
        assertTrue(
            runCatching {
                renewal.rejectAccess(identity, RefreshState.LoginRequired)
            }.exceptionOrNull() is AuthorizationException
        )
    }

    private fun withNotifications(test: suspend () -> Unit) = runBlocking {
        // Revoking a runtime grant kills the instrumentation process. Scope it to this test instead.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.adoptShellPermissionIdentity(
                Manifest.permission.POST_NOTIFICATIONS
            )
        }
        val preferences = InstallationPreferences(app)
        val originalLanguage = preferences.language
        try {
            assertTrue(manager.areNotificationsEnabled())
            test()
        } finally {
            app.denyNotifications = false
            preferences.language = originalLanguage
            SmsLoginAlert.clear(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                instrumentation.uiAutomation.dropShellPermissionIdentity()
            }
        }
    }

    private suspend fun receiveAlert(after: Long = 0L): StatusBarNotification {
        start(capture("Synthetic private SMS"))
        awaitForegroundRemoval()
        withTimeout(10_000) {
            while (manager.activeNotifications.none {
                    it.id == SmsLoginAlert.ID &&
                        it.postTime > after
                }
            ) {
                delay(25)
            }
        }
        assertTrue(uploads.tryReceive().isFailure)
        return manager.activeNotifications.single { it.id == SmsLoginAlert.ID }
    }

    @Test
    fun expiredSessionUpdatesOnePrivateAlertAfterTheForegroundServiceStops() = withNotifications {
        expireSession()
        val preferences = InstallationPreferences(app)
        var posted = 0L
        for (language in listOf(AppLanguage.English, AppLanguage.SimplifiedChinese)) {
            preferences.language = language
            val strings = app.notificationContext()
            val entry = receiveAlert(posted)
            posted = entry.postTime
            val alert = entry.notification
            assertEquals(
                NotificationManager.IMPORTANCE_HIGH,
                manager.getNotificationChannel(alert.channelId).importance
            )
            assertEquals(
                strings.getString(R.string.sms_login_title),
                alert.extras.getString(Notification.EXTRA_TITLE)
            )
            assertEquals(
                strings.getString(R.string.sms_login_message),
                alert.extras.getString(Notification.EXTRA_TEXT)
            )
            assertEquals(0, alert.flags and Notification.FLAG_ONLY_ALERT_ONCE)
        }
        if (uiEvidenceEnabled()) captureLoginAlert()
    }

    @Test
    @SdkSuppress(minSdkVersion = 33)
    fun deniedNotificationsAllowForwardingAndSuppressLoginAlerts() = withNotifications {
        app.denyNotifications = true
        start(capture("Synthetic authorized SMS"))
        val upload = withTimeout(10_000) { uploads.receive() }
        assertTrue(upload.authorized)
        finish(upload)
        awaitForegroundRemoval()
        expireSession()
        start(capture("Synthetic blocked SMS"))
        awaitForegroundRemoval()
        assertTrue(uploads.tryReceive().isFailure)
        assertTrue(manager.activeNotifications.none { it.id == SmsLoginAlert.ID })
    }

    @Test
    fun dismissedAlertReturnsOnNextBlockedSmsAndOpensHome() = withNotifications {
        expireSession()
        app.withExpiredSender {
            val first = receiveAlert()
            app.swipeLoginAlert()
            awaitAlertRemoval()
            receiveAlert(first.postTime)
            app.tapLoginAlertAndVerifyHome()
            awaitAlertRemoval()
        }
    }

    @Test
    fun successfulSenderRestorationClearsOutstandingAlert() = withNotifications {
        expireSession()
        app.withExpiredSender { restoration ->
            receiveAlert()
            restoration.restore()
            assertEquals(RestorationState.Restored, restoration.state.value)
            awaitAlertRemoval()
        }
    }

    private suspend fun awaitAlertRemoval() = withTimeout(10_000) {
        while (manager.activeNotifications.any { it.id == SmsLoginAlert.ID }) delay(25)
    }

    private fun captureLoginAlert() {
        val automation = instrumentation.uiAutomation
        runUiTestShell("cmd statusbar expand-notifications")
        try {
            automation.waitForIdle(1_000, 5_000)
            captureUiEvidence("285-login-alert.png")
        } finally {
            runUiTestShell("cmd statusbar collapse")
        }
    }

    @Test
    fun logoutAfterReceiverIntakeRejectsTheQueuedStart() = runBlocking {
        val queued = capture("Synthetic queued SMS")
        renewal.logout(store).await()
        assertEquals(RefreshState.LoggedOut, store.read().refreshState)
        assertStaleStart(queued)
    }

    @Test
    fun revocationAfterReceiverIntakeRejectsTheQueuedStart() = runBlocking {
        val queued = capture("Synthetic queued SMS")
        val identity = checkNotNull(store.read().identity)
        assertTrue(
            runCatching {
                renewal.rejectAccess(identity, RefreshState.RegistrationRevoked)
            }.exceptionOrNull() is AuthorizationException
        )
        assertEquals(RefreshState.RegistrationRevoked, store.read().refreshState)
        assertStaleStart(queued)
    }

    private suspend fun capture(body: String): Intent {
        val payload = body.toByteArray(Charsets.UTF_16BE)
        // SMS-DELIVER with a synthetic address, UCS-2 encoding and 2026-12-21 04:00 UTC timestamp.
        val pdu = "00040a912143658709000862211240000000".hexToByteArray() +
            byteArrayOf(payload.size.toByte()) + payload
        context.sendBroadcast(
            Intent(TEST_SMS_ACTION).setPackage(context.packageName)
                .putExtra("pdus", arrayOf(pdu))
                .putExtra("format", "3gpp")
        )
        return withTimeout(10_000) {
            forwardingReads.receive()
            starts.receive()
        }
    }

    private suspend fun start(intent: Intent) {
        assertEquals(serviceIntent.component, intent.component)
        context.startForegroundService(intent)
        withTimeout(10_000) { forwardingReads.receive() }
        instrumentation.waitForIdleSync()
    }

    private suspend fun assertStaleStart(intent: Intent) {
        start(intent)
        awaitForegroundRemoval()
        assertTrue(uploads.tryReceive().isFailure)
        assertEquals(listOf(2L, 2L, 2L), store.items.map { it.encryptions })
    }

    private suspend fun finish(upload: PendingUpload) {
        instrumentation.runOnMainSync { upload.release.complete(Unit) }
        withTimeout(10_000) { upload.returned.await() }
        instrumentation.waitForIdleSync()
    }

    private fun assertForeground() {
        assertTrue(runningService()?.foreground == true)
        assertTrue(foregroundStops.tryReceive().isFailure)
        // Android retains the notification object even when the user has not granted notification permission.
        assertTrue(serviceDump().contains("foregroundNoti=Notification("))
    }

    private suspend fun awaitForegroundRemoval() {
        // A removal request is observable even if Android suppressed or deferred posting.
        assertEquals(
            Service.STOP_FOREGROUND_REMOVE,
            withTimeout(10_000) {
                foregroundStops.receive()
            }
        )
        awaitStopped()
        instrumentation.waitForIdleSync()
        while (true) {
            val flags = foregroundStops.tryReceive().getOrNull() ?: break
            assertEquals(Service.STOP_FOREGROUND_REMOVE, flags)
        }
        withTimeout(10_000) {
            while (manager.activeNotifications.any {
                    it.id == SmsForwardingService.NOTIFICATION &&
                        it.notification.channelId == SmsForwardingService.CHANNEL
                }
            ) {
                delay(25)
            }
        }
    }

    private suspend fun awaitStopped() = withTimeout(10_000) {
        while (runningService() != null) delay(25)
    }

    @Suppress("DEPRECATION")
    private fun runningService(): ActivityManager.RunningServiceInfo? =
        context.getSystemService(ActivityManager::class.java).getRunningServices(Int.MAX_VALUE)
            .singleOrNull { it.service == serviceIntent.component }

    private fun serviceDump(): String {
        val component = checkNotNull(serviceIntent.component).flattenToString()
        val descriptor = instrumentation.uiAutomation.executeShellCommand(
            "dumpsys activity services $component"
        )
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use {
            it.readText()
        }
    }

    private class PendingUpload(
        val messageId: String,
        val items: List<DeliveryItem>,
        val authorized: Boolean
    ) {
        val release = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
    }

    companion object {
        private const val TEST_SMS_ACTION = "com.buddylabs.pinglide.test.SMS"
    }
}
