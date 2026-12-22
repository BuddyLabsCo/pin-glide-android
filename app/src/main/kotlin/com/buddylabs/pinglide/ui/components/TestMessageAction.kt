package com.buddylabs.pinglide.ui.components

import androidx.annotation.StringRes
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.domain.forwarding.DeliveryResult
import com.buddylabs.pinglide.domain.forwarding.TestMessageAttempt
import com.buddylabs.pinglide.domain.forwarding.TestMessageOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class TestMessageAction(
    private val scope: CoroutineScope,
    private val sendTest: suspend (String) -> TestMessageOutcome?
) {
    private val mutableState = MutableStateFlow(TestMessageState())
    val state = mutableState.asStateFlow()
    var pairingId: String? = null
        private set
    private var epoch = 0L
    private var operation: Job? = null
    private var attempt: TestMessageAttempt? = null

    fun enter(target: String?) {
        if (pairingId == target) return
        leave()
        pairingId = target
    }

    fun leave() {
        attempt?.invalidate()
        attempt = null
        leaveForLoginLoss()
    }

    fun leaveForLoginLoss() {
        epoch++
        operation?.cancel()
        operation = null
        pairingId = null
        mutableState.value = TestMessageState()
    }

    fun send(noticeMillis: Long?, expireAllFeedback: Boolean = false) {
        val target = pairingId ?: return
        if (state.value.pending) return
        operation?.cancel()
        attempt?.invalidate()
        val currentAttempt = TestMessageAttempt()
        attempt = currentAttempt
        val expected = epoch
        mutableState.value = TestMessageState(pending = true)
        operation = scope.launch(currentAttempt) {
            val result = sendTest(target)
            if (expected == epoch) {
                mutableState.value = TestMessageState(outcome = result)
                if (noticeMillis != null && result != null &&
                    (expireAllFeedback || result.detailsNoticeLabel != null)
                ) {
                    delay(noticeMillis)
                    mutableState.value = TestMessageState()
                }
            }
        }
    }
}

@get:StringRes
internal val TestMessageOutcome.detailsNoticeLabel: Int?
    get() = when {
        priorUncertainty && feedbackResult == DeliveryResult.Uncertain ->
            R.string.home_test_uncertain_notice

        pairingRemoved -> R.string.home_test_pairing_removed

        result == DeliveryResult.Received -> R.string.pairing_test_received

        result == DeliveryResult.Offline -> R.string.home_test_offline_notice

        result == DeliveryResult.AckTimeout -> R.string.home_test_ack_timeout_notice

        result == DeliveryResult.Uncertain -> R.string.home_test_uncertain_notice

        result == DeliveryResult.SendFailed -> R.string.pairing_test_send_failed

        result == DeliveryResult.Interrupted -> R.string.pairing_test_interrupted

        result == DeliveryResult.RequestError -> R.string.pairing_test_request_error

        result == DeliveryResult.NoKey -> R.string.home_test_no_target_notice

        result == DeliveryResult.LoginRequired -> R.string.home_test_login_notice

        result == DeliveryResult.AccessRefreshed -> R.string.pairing_test_access_refreshed

        else -> null
    }

data class TestMessageState(val pending: Boolean = false, val outcome: TestMessageOutcome? = null)
