package com.buddylabs.pinglide.smoke

import android.app.UiAutomation
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.BuildConfig
import com.buddylabs.pinglide.app.PinGlideApplication
import com.buddylabs.pinglide.data.service.serviceHttpClient
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

// Dedicated development identity. Keep these inputs inside instrumentation.
private const val SMOKE_USERNAME = "foo"
private const val SMOKE_PASSWORD = "123456"

/** The success smoke uses this scope immediately after registering its disposable Sender. */
internal suspend fun <T> PinGlideApplication.withDisposableSmokeReceiver(
    senderId: String,
    test: suspend (DisposableReceiver) -> T
): T {
    require(BuildConfig.SERVICE_URL.isNotBlank())
    val client = serviceHttpClient(debug = BuildConfig.DEBUG)
    try {
        return SmokeTeardown(
            BuildConfig.SERVICE_URL,
            client,
            credentialRenewal,
            ownPairings,
            accountSenders,
            senderRevocation,
            authorization,
            authenticate = { action -> withSmokeSignIn(action) }
        ).run(senderId, test)
    } finally {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}

/** Drive the real system-browser form while the product OIDC operation awaits its callback. */
internal suspend fun <T> withSmokeSignIn(action: suspend () -> T): T = coroutineScope {
    val operation = async { action() }
    withTimeout(90_000) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        while (!operation.isCompleted) {
            // Work only in browser web content, with the password and username form visible.
            val document = automation.webDocument()
            if (document != null && submitCredentials(document, automation)) break
            delay(250)
        }
    }
    operation.await()
}

private suspend fun submitCredentials(
    document: AccessibilityNodeInfo,
    automation: UiAutomation
): Boolean {
    val nodes = document.descendants().toList()
    val password =
        nodes.singleOrNull { it.isEditable && it.isPassword && it.isVisibleToUser } ?: return false
    val username =
        nodes.singleOrNull { it.isEditable && !it.isPassword && it.isVisibleToUser } ?: return false
    // Service requires auth_time strictly after the whole second of owner context issuance.
    delay(1_100)
    check(username.enterText(SMOKE_USERNAME) && password.enterText(SMOKE_PASSWORD)) {
        "Smoke credential entry failed"
    }
    withTimeout(10_000) {
        while (true) {
            val submit = automation.webDocument()?.descendants()?.firstNotNullOfOrNull { node ->
                val signIn = listOf(node.text, node.contentDescription).any { label ->
                    label?.toString()?.trim()?.lowercase() in
                        setOf("sign in", "log in", "login", "登录", "登錄")
                }
                if (node.isVisibleToUser && signIn) node.clickableAncestor() else null
            }
            if (submit != null) {
                check(submit.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    "Smoke sign-in submission failed"
                }
                break
            }
            delay(250)
        }
    }
    return true
}

private fun AccessibilityNodeInfo.enterText(value: String): Boolean = performAction(
    AccessibilityNodeInfo.ACTION_SET_TEXT,
    Bundle().apply {
        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
    }
)

private fun AccessibilityNodeInfo.clickableAncestor(): AccessibilityNodeInfo? =
    generateSequence(this) { it.parent }.takeWhile { it.className != "android.webkit.WebView" }
        .firstOrNull { it.isClickable && it.isEnabled }

private fun UiAutomation.webDocument(): AccessibilityNodeInfo? = rootInActiveWindow
    ?.descendants()?.firstOrNull { it.className == "android.webkit.WebView" }

private fun AccessibilityNodeInfo.descendants(): Sequence<AccessibilityNodeInfo> = sequence {
    yield(this@descendants)
    for (index in 0 until childCount) getChild(index)?.let { yieldAll(it.descendants()) }
}
