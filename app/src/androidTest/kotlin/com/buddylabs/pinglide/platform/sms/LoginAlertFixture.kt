package com.buddylabs.pinglide.platform.sms

import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.app.MainActivity
import com.buddylabs.pinglide.app.TestPinGlideApplication
import com.buddylabs.pinglide.data.storage.ProtectedIdentityStore
import com.buddylabs.pinglide.data.storage.SetupPreferences
import com.buddylabs.pinglide.domain.forwarding.messageIdentity
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.SenderRestoration
import com.buddylabs.pinglide.platform.crypto.SnapshotProtection
import com.buddylabs.pinglide.ui.components.runUiTestShell
import java.io.File
import java.security.KeyStore
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

internal suspend fun TestPinGlideApplication.withExpiredSender(
    test: suspend (SenderRestoration) -> Unit
) {
    val snapshot = File(noBackupFilesDir, "identity.snapshot")
    check(!snapshot.exists() && !File(noBackupFilesDir, "identity.logged-out").exists()) {
        "Login alert tests require a fresh Sender installation"
    }
    val alias = "pinglide.snapshot.login-alert-${UUID.randomUUID()}"
    val store = ProtectedIdentityStore(noBackupFilesDir, SnapshotProtection(alias))
    val setup = getSharedPreferences("setup", Context.MODE_PRIVATE)
    val savedCompletion = setup.all["setup_completed"] as Boolean?
    try {
        check(store.accept(store.read().generation, messageIdentity(Instant.now()), LoginAttempt()))
        val current = store.read()
        check(store.updateRenewal(current, current.copy(refreshState = RefreshState.LoginRequired)))
        SetupPreferences(this).complete()
        credentialRenewal.recover()
        test(
            SenderRestoration(
                store,
                { error("Unexpected external login") },
                { _, _, _, _ -> messageIdentity(Instant.now(), "restored") },
                credentialRenewal,
                { "Test Sender" }
            )
        )
    } finally {
        accountSession.clearPresentation()
        setup.edit().apply {
            if (savedCompletion == null) {
                remove("setup_completed")
            } else {
                putBoolean("setup_completed", savedCompletion)
            }
        }.apply()
        check(!snapshot.exists() || snapshot.delete())
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        credentialRenewal.recover()
    }
}

internal suspend fun TestPinGlideApplication.swipeLoginAlert() {
    withLoginAlertBounds { bounds ->
        val y = bounds.centerY()
        val right = resources.displayMetrics.widthPixels - 1
        runUiTestShell("input swipe ${bounds.left} $y $right $y 150")
    }
}

internal suspend fun TestPinGlideApplication.tapLoginAlertAndVerifyHome() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
    try {
        withLoginAlertBounds { bounds ->
            runUiTestShell("input tap ${bounds.centerX()} ${bounds.centerY()}")
        }
        val home = checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 10_000))
        try {
            awaitText(notificationContext().getString(R.string.home_login_title), packageName)
        } finally {
            instrumentation.runOnMainSync { home.finish() }
            instrumentation.waitForIdleSync()
        }
    } finally {
        instrumentation.removeMonitor(monitor)
    }
}

private suspend fun TestPinGlideApplication.withLoginAlertBounds(action: (Rect) -> Unit) {
    runUiTestShell("cmd statusbar expand-notifications")
    try {
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(500, 5_000)
        val title = notificationContext().getString(R.string.sms_login_title)
        val node = awaitText(title, "com.android.systemui")
        action(Rect().also(node::getBoundsInScreen))
    } finally {
        runUiTestShell("cmd statusbar collapse")
    }
}

private suspend fun awaitText(text: String, owner: String): AccessibilityNodeInfo =
    withTimeout(10_000) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun find() = automation.rootInActiveWindow?.takeIf { it.packageName == owner }
            ?.visibleText(text)
        var node = find()
        while (node == null) {
            delay(100)
            node = find()
        }
        node
    }

private fun AccessibilityNodeInfo.visibleText(expected: String): AccessibilityNodeInfo? {
    if (isVisibleToUser && text?.contains(expected) == true) return this
    for (index in 0 until childCount) {
        getChild(index)?.visibleText(expected)?.let { return it }
    }
    return null
}
