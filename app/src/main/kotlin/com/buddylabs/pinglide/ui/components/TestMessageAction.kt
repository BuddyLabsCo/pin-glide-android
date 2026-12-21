package com.buddylabs.pinglide.ui.components

import androidx.annotation.StringRes
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.domain.forwarding.DeliveryResult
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

    fun enter(target: String?) {
        if (pairingId == target) return
        leave()
        pairingId = target
    }

    fun leave() {
        epoch++
        operation?.cancel()
        operation = null
        pairingId = null
        mutableState.value = TestMessageState()
    }

    fun send(noticeMillis: Long?, announceSuccess: Boolean = noticeMillis == null) {
        val target = pairingId ?: return
        if (state.value.pending || state.value.announceReceived) return
        operation?.cancel()
        val expected = epoch
        mutableState.value = TestMessageState(pending = true)
        operation = scope.launch {
            val result = sendTest(target)
            if (expected == epoch) {
                val received = result?.result == DeliveryResult.Received
                mutableState.value = TestMessageState(
                    outcome = result,
                    announceReceived = received && announceSuccess
                )
                if (noticeMillis != null && result != null &&
                    (announceSuccess || result.detailsNoticeLabel != null)
                ) {
                    delay(noticeMillis)
                    mutableState.value = TestMessageState()
                }
            }
        }
    }

    fun consumeSuccess(): Boolean {
        if (!state.value.announceReceived) return false
        mutableState.value = state.value.copy(announceReceived = false)
        return true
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

        result == DeliveryResult.AccessRefreshed -> R.string.pairing_test_access_refreshed

        else -> null
    }

data class TestMessageState(
    val pending: Boolean = false,
    val outcome: TestMessageOutcome? = null,
    val announceReceived: Boolean = false
)
