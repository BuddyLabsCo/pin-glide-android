package com.buddylabs.pinglide.smoke

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.BuildConfig
import com.buddylabs.pinglide.app.PinGlideApplication
import com.buddylabs.pinglide.data.service.serviceHttpClient
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import com.buddylabs.pinglide.platform.oidc.OidcAuthorization
import com.buddylabs.pinglide.platform.oidc.OidcBrowserTransaction
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

// Dedicated development identity. Keep these inputs inside instrumentation.
private const val SMOKE_USERNAME = "foo"
private const val SMOKE_PASSWORD = "123456"

/** Use the real product authorization and owners for each smoke phase. */
internal suspend fun <T> PinGlideApplication.withSmokeTeardown(
    action: suspend (SmokeTeardown) -> T
): T {
    require(BuildConfig.SERVICE_URL.isNotBlank())
    val client = serviceHttpClient(debug = BuildConfig.DEBUG).newBuilder()
        .addInterceptor { chain ->
            try {
                chain.proceed(chain.request()).also {
                    Log.i("SenderSmokeService", "HTTP ${it.code}")
                }
            } catch (failure: IOException) {
                Log.i("SenderSmokeService", "HTTP transport failure")
                throw failure
            }
        }.build()
    try {
        return action(
            SmokeTeardown(
                BuildConfig.SERVICE_URL,
                client,
                credentialRenewal,
                ownPairings,
                accountSenders,
                senderRevocation,
                authorization,
                onFailure = ::recordSmokeFailureSurface,
                authenticate = { target, action -> withSmokeSignIn(target, action) }
            )
        )
    } finally {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}

internal fun smokeInvocation(): String? = InstrumentationRegistry.getArguments()
    .getString("smokeInvocation")?.takeIf {
        it in
            setOf("loginAndPair", "restoreDeliverAndTeardown", "restoreDeliverAndTeardown-recovery")
    }

internal fun recordSmokeFailureSurface() {
    runCatching {
        val invocation = smokeInvocation() ?: return@runCatching
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val foreground = runCatching {
            instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString()
        }.getOrNull()
        val surface = when (foreground) {
            instrumentation.targetContext.packageName -> "Sender"
            "com.android.chrome" -> "Chrome"
            else -> "Other"
        }
        Log.i("SenderSmoke", "Failure surface $invocation $surface")
    }
}

/** Drive the real system-browser form while the product OIDC operation awaits its callback. */
internal suspend fun <T> PinGlideApplication.withSmokeSignIn(
    targetId: String?,
    action: suspend () -> T
): T = coroutineScope {
    val authorization = this@withSmokeSignIn.authorization
    check(authorization.currentBrowserTransaction() == null) { "Smoke sign-in already active" }
    withTimeout(90_000) {
        val operation = async { action() }
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val info = automation.serviceInfo
        val originalFlags = info.flags
        info.flags = originalFlags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        automation.serviceInfo = info
        val submitted = try {
            awaitOwnerSignIn(authorization, targetId, operation) { transaction ->
                if (automation.dismissChromeSetup(transaction)) return@awaitOwnerSignIn false
                val document = automation.browserPage(authorization, transaction)?.document
                if (document?.credentialField(password = false) != null &&
                    document.credentialField(password = true) != null
                ) {
                    submitCredentials(authorization, transaction, automation, document.windowId)
                    true
                } else {
                    false
                }
            }
        } finally {
            info.flags = originalFlags
            automation.serviceInfo = info
        }
        operation.await().also { check(submitted) { "Smoke browser form was not submitted" } }
    }
}

private fun UiAutomation.dismissChromeSetup(transaction: OidcBrowserTransaction): Boolean {
    val chrome = "com.android.chrome"
    if (transaction.browserPackage != chrome) return false
    val root = rootInActiveWindow ?: return false
    val dismiss = root.browserNode(chrome, "signin_fre_dismiss_button")
        ?.takeIf { it.text?.toString() == "Stay signed out" }
        ?: root.browserNode(chrome, "negative_button")
            ?.takeIf { it.text?.toString() == "No thanks" }
        ?: return false
    if (!dismiss.performAction(AccessibilityNodeInfo.ACTION_CLICK)) tapVerifiedButton(dismiss)
    return true
}

internal suspend fun awaitOwnerSignIn(
    authorization: OidcAuthorization,
    targetId: String?,
    operation: Job,
    trySubmit: suspend (OidcBrowserTransaction) -> Boolean
): Boolean {
    var transactionId: String? = null
    while (!operation.isCompleted) {
        val transaction = authorization.currentBrowserTransaction()
        if (transaction != null) {
            val expected = if (targetId == null) {
                transaction.purpose == IdentityPurpose.ExplicitLogin &&
                    transaction.targetId == null && !transaction.hasRecoveryBinding
            } else {
                transaction.isRevocationFor(targetId)
            }
            check(expected) { "Smoke sign-in operation changed" }
            check(transactionId == null || transactionId == transaction.id) {
                "Smoke sign-in transaction changed"
            }
            transactionId = transaction.id
            if (transaction.browserPackage != null && transaction.authorizationOrigin != null &&
                trySubmit(transaction)
            ) {
                return true
            }
        }
        delay(250)
    }
    return false
}

private suspend fun submitCredentials(
    authorization: OidcAuthorization,
    transaction: OidcBrowserTransaction,
    automation: UiAutomation,
    windowId: Int
) {
    suspend fun document() = checkNotNull(
        automation.trustedDocument(authorization, transaction, windowId)
    ) { "Smoke sign-in page changed or cannot be verified" }
    // Service requires auth_time strictly after the whole second of owner context issuance.
    delay(1_100)
    check(document().credentialField(password = false)?.enterText(SMOKE_USERNAME) == true) {
        "Smoke credential entry failed"
    }
    check(document().credentialField(password = true)?.enterText(SMOKE_PASSWORD) == true) {
        "Smoke credential entry failed"
    }
    withTimeout(10_000) {
        while (true) {
            val submit = document().descendants().firstNotNullOfOrNull { node ->
                val signIn = listOf(node.text, node.contentDescription).any { label ->
                    label?.toString()?.trim()?.lowercase() in
                        setOf("sign in", "log in", "login", "登录", "登錄")
                }
                if (node.isVisibleToUser && signIn) node.clickableAncestor() else null
            }
            if (submit != null) {
                check(authorization.currentBrowserTransaction() == transaction)
                if (automation.tapVerifiedButton(submit)) {
                    Log.i("SenderSmoke", "Browser form submitted")
                    break
                }
            }
            delay(250)
        }
    }
}

private fun UiAutomation.tapVerifiedButton(button: AccessibilityNodeInfo): Boolean {
    if (!button.isVisibleToUser || !button.isEnabled ||
        rootInActiveWindow?.windowId != button.windowId
    ) {
        return false
    }
    val bounds = Rect().also(button::getBoundsInScreen)
    if (bounds.isEmpty) return false
    val downTime = SystemClock.uptimeMillis()
    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
        val event = MotionEvent.obtain(
            downTime,
            SystemClock.uptimeMillis(),
            action,
            bounds.exactCenterX(),
            bounds.exactCenterY(),
            0
        ).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        try {
            check(injectInputEvent(event, true)) { "Smoke sign-in submission failed" }
        } finally {
            event.recycle()
        }
    }
    return true
}

private fun AccessibilityNodeInfo.credentialField(password: Boolean): AccessibilityNodeInfo? =
    descendants().singleOrNull { it.isEditable && it.isPassword == password && it.isVisibleToUser }

private fun AccessibilityNodeInfo.enterText(value: String): Boolean = performAction(
    AccessibilityNodeInfo.ACTION_SET_TEXT,
    Bundle().apply {
        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
    }
)

private fun AccessibilityNodeInfo.clickableAncestor(): AccessibilityNodeInfo? =
    generateSequence(this) { it.parent }.takeWhile { it.className != "android.webkit.WebView" }
        .firstOrNull { it.isClickable && it.isEnabled }

private suspend fun UiAutomation.trustedDocument(
    authorization: OidcAuthorization,
    transaction: OidcBrowserTransaction,
    windowId: Int
): AccessibilityNodeInfo? {
    val page = browserPage(authorization, transaction, windowId) ?: return null
    val browserPackage = checkNotNull(transaction.browserPackage)
    val displayedAddress = page.address.text.toString()
    if (transaction.matches(browserPackage, displayedAddress)) return page.document
    // Chrome Custom Tabs elide the scheme. Verify its native Page Info before using the form.
    if (browserPackage != "com.android.chrome") return null
    verifyChromePageInfo(authorization, transaction, page.address)
    val returned = withTimeout(5_000) {
        var current = browserPage(authorization, transaction, windowId)
        while (current == null) {
            delay(100)
            current = browserPage(authorization, transaction, windowId)
        }
        current
    }
    if (returned.address.text.toString() != displayedAddress) return null
    return returned.document
}

private class BrowserPage(val address: AccessibilityNodeInfo, val document: AccessibilityNodeInfo)

private suspend fun UiAutomation.browserPage(
    authorization: OidcAuthorization,
    transaction: OidcBrowserTransaction,
    windowId: Int? = null
): BrowserPage? {
    if (authorization.currentBrowserTransaction() != transaction) return null
    val browserPackage = transaction.browserPackage ?: return null
    val root = rootInActiveWindow ?: return null
    if (root.packageName?.toString() != browserPackage) return null
    if (windowId != null && root.windowId != windowId) return null
    val address = root.browserNode(browserPackage, "url_bar")?.takeUnless { it.isFocused }
        ?: return null
    val text = address.text?.toString() ?: return null
    if (!transaction.matches(browserPackage, text) &&
        !transaction.matches(browserPackage, "https://$text")
    ) {
        return null
    }
    val document = root.webDocument(browserPackage) ?: return null
    return BrowserPage(address, document)
}

private fun AccessibilityNodeInfo.webDocument(browserPackage: String): AccessibilityNodeInfo? =
    descendants().singleOrNull {
        it.className == "android.webkit.WebView" && it.isVisibleToUser &&
            it.packageName?.toString() == browserPackage && it.windowId == windowId
    }

private suspend fun UiAutomation.verifyChromePageInfo(
    authorization: OidcAuthorization,
    transaction: OidcBrowserTransaction,
    address: AccessibilityNodeInfo
) {
    val browserPackage = checkNotNull(transaction.browserPackage)
    val toolbar = rootInActiveWindow?.browserNode(browserPackage, "title_url_container")
    check(
        toolbar?.windowId == address.windowId &&
            toolbar.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    ) {
        "Smoke browser Page Info unavailable"
    }
    try {
        val wrapper = awaitBrowserNode(authorization, transaction, "page_info_url_wrapper")
        if (wrapper.browserNode(browserPackage, "page_info_url") == null) {
            check(wrapper.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                "Smoke browser URL unavailable"
            }
        }
        val url = awaitBrowserNode(authorization, transaction, "page_info_url")
        val root = checkNotNull(rootInActiveWindow)
        val connection = root.browserNode(browserPackage, "page_info_connection_row")
            ?.browserNode(browserPackage, "page_info_row_title")
        check(
            root.windowId == url.windowId &&
                transaction.matches(url.packageName?.toString(), url.text?.toString()) &&
                connection?.text?.toString() == "Connection is secure"
        ) { "Smoke browser HTTPS origin could not be verified" }
    } finally {
        if (rootInActiveWindow?.browserNode(browserPackage, "page_info_url_wrapper") != null) {
            check(performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) {
                "Smoke browser Page Info did not close"
            }
        }
    }
}

private suspend fun UiAutomation.awaitBrowserNode(
    authorization: OidcAuthorization,
    transaction: OidcBrowserTransaction,
    resourceId: String
): AccessibilityNodeInfo = withTimeout(5_000) {
    val browserPackage = checkNotNull(transaction.browserPackage)
    var node: AccessibilityNodeInfo? = null
    while (node == null) {
        check(authorization.currentBrowserTransaction() == transaction) {
            "Smoke sign-in transaction changed"
        }
        node = rootInActiveWindow?.browserNode(browserPackage, resourceId)
        if (node == null) delay(100)
    }
    node
}

// shortcut: Chrome-style native chrome IDs and en-US Page Info; extend for other verified browsers.
private fun AccessibilityNodeInfo.browserNode(
    browserPackage: String,
    resourceId: String
): AccessibilityNodeInfo? {
    if (packageName?.toString() != browserPackage) return null
    return findAccessibilityNodeInfosByViewId("$browserPackage:id/$resourceId")
        .singleOrNull { node ->
            node.isVisibleToUser && node.windowId == windowId &&
                node.packageName?.toString() == browserPackage &&
                generateSequence(node) {
                    it.parent
                }.none { it.className == "android.webkit.WebView" }
        }
}

private fun AccessibilityNodeInfo.descendants(): Sequence<AccessibilityNodeInfo> = sequence {
    yield(this@descendants)
    for (index in 0 until childCount) getChild(index)?.let { yieldAll(it.descendants()) }
}
