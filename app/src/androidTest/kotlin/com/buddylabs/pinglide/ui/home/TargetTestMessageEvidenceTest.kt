package com.buddylabs.pinglide.ui.home

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.domain.forwarding.DeliveryResult
import com.buddylabs.pinglide.domain.forwarding.TestMessageOutcome
import com.buddylabs.pinglide.domain.pairing.Presence
import com.buddylabs.pinglide.domain.pairing.RemotePairing
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.ui.components.captureSettledUiEvidence
import com.buddylabs.pinglide.ui.components.detailsNoticeLabel
import com.buddylabs.pinglide.ui.components.withSystemFontScale
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class TargetTestMessageEvidenceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @After
    fun stopFixture() = scope.cancel()

    @Test
    fun lightChineseFeedback() = verifyFeedback(false, false)

    @Test
    fun darkChineseFeedback() = verifyFeedback(true, false)

    @Test
    fun lightLargeEnglishFeedback() = verifyFeedback(false, true)

    @Test
    fun darkLargeEnglishFeedback() = verifyFeedback(true, true)

    private fun verifyFeedback(dark: Boolean, large: Boolean) {
        compose.withSystemFontScale(if (large) 2f else 1f) {
            verifyStates(dark, large)
        }
    }

    private fun verifyStates(dark: Boolean, large: Boolean) {
        val configuration = Configuration(compose.activity.resources.configuration).apply {
            setLocale(if (large) Locale.ENGLISH else Locale.SIMPLIFIED_CHINESE)
        }
        val resources = compose.activity.createConfigurationContext(configuration).resources
        val target = if (large) "My computer" else "我的电脑"
        val other = if (large) "Office computer" else "办公室电脑"
        val language = if (large) AppLanguage.English else AppLanguage.SimplifiedChinese
        val mode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        val suffix = "${if (dark) "dark" else "light"}-${if (large) "en-2" else "zh-1"}"
        val now = Instant.now().toString()
        val sent = mutableListOf<String>()
        var response = CompletableDeferred<TestMessageOutcome>()
        renderReadyHome(
            compose,
            listOf(
                RemotePairing("home", "receiver-home", target, Presence.Online, now),
                RemotePairing("office", "receiver-office", other, Presence.Offline, now)
            ),
            scope,
            language = language,
            nightMode = mode,
            accessibilityManager = textTimeoutAccessibility(120_000),
            sendTest = { pairingId ->
                sent += pairingId
                response.await()
            }
        ) { error("Unexpected Pairing removal") }
        compose.onNodeWithText(target).performClick()
        val inSheet = hasAnyAncestor(
            SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, target)
        )
        val send = compose.onNode(
            inSheet and hasText(resources.getString(R.string.pairing_test_send))
        )
        val sending = compose.onNode(
            inSheet and hasText(resources.getString(R.string.pairing_test_sending)) and
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        )
        val rename = compose.onNode(inSheet and hasText(resources.getString(R.string.home_rename)))
        val states = listOf(
            Triple("received", DeliveryResult.Received, R.string.pairing_test_received),
            Triple("offline", DeliveryResult.Offline, R.string.home_test_offline_notice),
            Triple("rejected", DeliveryResult.InvalidPairing, R.string.home_test_pairing_removed),
            Triple("send-failed", DeliveryResult.SendFailed, R.string.pairing_test_send_failed),
            Triple("ack-timeout", DeliveryResult.AckTimeout, R.string.home_test_ack_timeout_notice),
            Triple("interrupted", DeliveryResult.Interrupted, R.string.pairing_test_interrupted),
            Triple(
                "request-error",
                DeliveryResult.RequestError,
                R.string.pairing_test_request_error
            ),
            Triple("uncertain", DeliveryResult.Uncertain, R.string.home_test_uncertain_notice),
            Triple("no-target", DeliveryResult.NoKey, R.string.home_test_no_target_notice),
            Triple(
                "access-refreshed",
                DeliveryResult.AccessRefreshed,
                R.string.pairing_test_access_refreshed
            ),
            Triple("generic-rejected", DeliveryResult.Rejected, R.string.pairing_test_rejected),
            Triple(
                "invalid-pairing",
                DeliveryResult.InvalidPairing,
                R.string.pairing_test_invalid_pairing
            ),
            Triple(
                "invalid-payload",
                DeliveryResult.InvalidPayload,
                R.string.pairing_test_invalid_payload
            ),
            Triple(
                "unsupported-encryption",
                DeliveryResult.UnsupportedEncryption,
                R.string.pairing_test_unsupported_encryption
            ),
            Triple(
                "duplicate-target",
                DeliveryResult.DuplicateTarget,
                R.string.pairing_test_duplicate_target
            )
        )
        states.forEachIndexed { index, (name, result, label) ->
            compose.runOnIdle { response = CompletableDeferred() }
            send.performScrollTo().assertIsDisplayed().assertIsEnabled()
            rename.performScrollTo()
            val sendBounds = send.getUnclippedBoundsInRoot()
            assertTrue(sendBounds.bottom - sendBounds.top >= 48.dp)
            val renameBounds = rename.getUnclippedBoundsInRoot()
            send.performClick()
            sending.assertIsDisplayed().assertIsNotEnabled()
            if (index == 0) captureSettledUiEvidence("245-pending-$suffix.png", sending)
            val outcome = TestMessageOutcome(target, result, pairingRemoved = name == "rejected")
            compose.runOnIdle { response.complete(outcome) }
            val inline = outcome.detailsNoticeLabel == null
            val message = if (inline) {
                resources.getString(
                    R.string.pairing_test_target_result,
                    target,
                    resources.getString(label)
                )
            } else {
                resources.getString(label)
            }
            val notice = compose.onNode(inSheet and hasText(message))
            notice.assertIsDisplayed()
            send.assertIsEnabled()
            if (inline) {
                notice.assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite
                    )
                )
            } else {
                assertEquals(renameBounds, rename.getUnclippedBoundsInRoot())
            }
            captureSettledUiEvidence("245-review-$name-$suffix.png", notice)
            compose.runOnIdle { assertEquals(List(index + 1) { "home" }, sent) }
        }
    }
}
