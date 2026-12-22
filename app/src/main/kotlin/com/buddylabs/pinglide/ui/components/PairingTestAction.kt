package com.buddylabs.pinglide.ui.components

import android.view.View
import android.widget.TextView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.AccessibilityManager
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.domain.forwarding.DeliveryResult
import com.buddylabs.pinglide.domain.forwarding.TestMessageOutcome
import kotlin.math.roundToInt

internal const val TEST_NOTICE_MILLIS = 4_000L

@Composable
internal fun PairingTestAction(
    action: TestMessageAction,
    content: @Composable (
        button: @Composable () -> Unit,
        notice: @Composable (bottomOffset: Dp?) -> Unit
    ) -> Unit
) {
    val state by action.state.collectAsState()
    val accessibility = LocalAccessibilityManager.current
    content(
        {
            PairingTestButton(state.pending) {
                action.send(
                    accessibility?.calculateRecommendedTimeoutMillis(
                        TEST_NOTICE_MILLIS,
                        containsText = true
                    ) ?: TEST_NOTICE_MILLIS,
                    expireAllFeedback = true
                )
            }
        },
        { bottomOffset ->
            state.outcome?.let { delivery ->
                val message = testMessageFeedbackText(delivery)
                if (bottomOffset == null) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        FeedbackPill(message, accessible = true, modifier = Modifier)
                    }
                } else {
                    PairingTestNotice(
                        message = message,
                        anchor = null,
                        headerBottom = 0f,
                        alignBottom = false,
                        bottomOffset = bottomOffset,
                        modifier = Modifier.fillMaxSize(),
                        accessible = true
                    )
                }
            }
        }
    )
}

@Composable
private fun PairingTestButton(pending: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Button(
        onClick = onClick,
        enabled = !pending,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .alpha(if (pending) 0.38f else 1f).semantics {
                liveRegion = LiveRegionMode.Polite
            },
        colors = ButtonDefaults.buttonColors(
            disabledContainerColor = colors.primary,
            disabledContentColor = colors.onPrimary
        ),
        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 8.dp)
    ) {
        Icon(painterResource(R.drawable.ic_send), null, Modifier.size(22.dp))
        Spacer(Modifier.size(8.dp))
        Text(testMessageButtonLabel(pending), fontWeight = FontWeight.Bold)
    }
}

@Composable
internal fun testMessageButtonLabel(pending: Boolean): String =
    stringResource(if (pending) R.string.pairing_test_sending else R.string.pairing_test_send)

@Composable
internal fun PairingTestFeedback(outcome: TestMessageOutcome?, modifier: Modifier = Modifier) {
    outcome?.let { delivery ->
        Text(
            testMessageFeedbackText(delivery),
            modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite }
        )
    }
}

@Composable
private fun testMessageFeedbackText(delivery: TestMessageOutcome): String {
    val label = testMessageLabels.getValue(delivery.feedbackResult)
    return if (delivery.feedbackResult == DeliveryResult.Received ||
        delivery.targetAlias.isBlank()
    ) {
        stringResource(label)
    } else {
        stringResource(
            R.string.pairing_test_target_result,
            delivery.targetAlias,
            stringResource(label)
        )
    }
}

@Composable
internal fun AnchoredPairingTestAction(
    action: TestMessageAction,
    accessibility: AccessibilityManager?,
    active: Boolean,
    headerBottom: Float,
    modifier: Modifier = Modifier,
    recoveryNotice: TestMessageOutcome? = null,
    headerTop: Float = Float.POSITIVE_INFINITY,
    content: @Composable (
        state: TestMessageState,
        send: () -> Unit,
        feedbackAnchor: Modifier,
        sendAnchor: Modifier
    ) -> Unit
) {
    val actionState by action.state.collectAsState()
    val state = recoveryNotice?.let { TestMessageState(outcome = it) } ?: actionState
    var dividerTop by remember { mutableFloatStateOf(0f) }
    var dividerVisible by remember { mutableStateOf(false) }
    var sendVisible by remember { mutableStateOf(false) }
    var viewportTop by remember { mutableFloatStateOf(0f) }
    Box(modifier.onGloballyPositioned { viewportTop = it.positionInRoot().y }) {
        content(
            state,
            {
                action.send(
                    accessibility?.calculateRecommendedTimeoutMillis(
                        TEST_NOTICE_MILLIS,
                        containsText = true
                    ) ?: TEST_NOTICE_MILLIS
                )
            },
            Modifier.onGloballyPositioned {
                dividerTop = it.positionInRoot().y
                dividerVisible = it.boundsInRoot().height > 0f
            },
            Modifier.onGloballyPositioned { sendVisible = it.boundsInRoot().height > 0f }
        )
        AnchoredTestFeedback(
            state.outcome.takeIf { active },
            dividerTop - viewportTop,
            dividerVisible,
            headerBottom - viewportTop,
            sendVisible || dividerVisible,
            dividerVisible && headerTop >= viewportTop
        )
    }
}

@Composable
private fun BoxScope.AnchoredTestFeedback(
    notice: TestMessageOutcome?,
    anchor: Float,
    dividerVisible: Boolean,
    headerBottom: Float,
    sendOrDividerVisible: Boolean,
    titleAndDividerVisible: Boolean
) {
    val label = notice?.detailsNoticeLabel
    val message = label?.let { stringResource(it) }.orEmpty()
    val result = notice?.feedbackResult
    val removed = notice?.pairingRemoved == true
    val alignBottom = result in setOf(DeliveryResult.Offline, DeliveryResult.AckTimeout)
    val fallbackEligible = result in setOf(
        DeliveryResult.SendFailed,
        DeliveryResult.Interrupted,
        DeliveryResult.RequestError,
        DeliveryResult.NoKey,
        DeliveryResult.LoginRequired,
        DeliveryResult.AccessRefreshed
    )
    val status = if (label != null && (removed || fallbackEligible)) {
        val alias = checkNotNull(notice).targetAlias.ifBlank {
            stringResource(R.string.home_target_device)
        }
        stringResource(R.string.pairing_test_target_result, alias, message)
    } else {
        message
    }
    PairingTestStatus(status, Modifier.align(Alignment.Center))
    if (label == null || (!sendOrDividerVisible && result == DeliveryResult.Received)) return
    val fallback = !dividerVisible && fallbackEligible
    PairingTestNotice(
        message = if (!titleAndDividerVisible && fallbackEligible) status else message,
        anchor = anchor.takeIf { dividerVisible || alignBottom },
        headerBottom = if (removed || fallback) headerBottom else 0f,
        alignBottom = alignBottom,
        bottomOffset = 164.dp.takeIf { result == DeliveryResult.Uncertain },
        modifier = Modifier.matchParentSize()
    )
}

@Composable
private fun PairingTestStatus(message: String, modifier: Modifier) {
    AndroidView(
        factory = { context ->
            TextView(context).apply {
                text = message
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                setTextColor(android.graphics.Color.TRANSPARENT)
            }
        },
        modifier = modifier.size(width = 120.dp, height = 24.dp),
        update = { if (it.text.toString() != message) it.text = message }
    )
}

@Composable
private fun PairingTestNotice(
    message: String,
    anchor: Float?,
    headerBottom: Float,
    alignBottom: Boolean,
    bottomOffset: Dp?,
    modifier: Modifier,
    accessible: Boolean = false
) {
    Layout(
        modifier = modifier,
        content = { FeedbackPill(message, accessible) }
    ) { measurables, constraints ->
        val notice = measurables.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        layout(constraints.maxWidth, constraints.maxHeight) {
            val maxTop = constraints.maxHeight - notice.height
            val minTop = headerBottom.roundToInt().coerceIn(0, maxTop)
            val top = when {
                bottomOffset != null -> maxTop - bottomOffset.roundToPx()
                anchor == null -> (minTop + maxTop) / 2
                alignBottom -> (anchor + 29.dp.toPx() - notice.height).roundToInt()
                else -> (anchor + 8.dp.toPx() - notice.height / 2f).roundToInt()
            }
            val visibleTop = top.coerceIn(minTop, maxTop)
            notice.placeRelative((constraints.maxWidth - notice.width) / 2, visibleTop)
        }
    }
}

private val testMessageLabels = mapOf(
    DeliveryResult.Received to R.string.pairing_test_received,
    DeliveryResult.Offline to R.string.pairing_test_offline,
    DeliveryResult.Rejected to R.string.pairing_test_rejected,
    DeliveryResult.SendFailed to R.string.pairing_test_send_failed,
    DeliveryResult.AckTimeout to R.string.pairing_test_ack_timeout,
    DeliveryResult.Interrupted to R.string.pairing_test_interrupted,
    DeliveryResult.RequestError to R.string.pairing_test_request_error,
    DeliveryResult.InvalidPairing to R.string.pairing_test_invalid_pairing,
    DeliveryResult.InvalidPayload to R.string.pairing_test_invalid_payload,
    DeliveryResult.UnsupportedEncryption to R.string.pairing_test_unsupported_encryption,
    DeliveryResult.DuplicateTarget to R.string.pairing_test_duplicate_target,
    DeliveryResult.Uncertain to R.string.pairing_test_uncertain,
    DeliveryResult.NoKey to R.string.pairing_test_no_key,
    DeliveryResult.LoginRequired to R.string.pairing_test_login,
    DeliveryResult.AccessRefreshed to R.string.pairing_test_access_refreshed
)
