package com.buddylabs.pinglide.ui.components

import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.domain.forwarding.DeliveryResult
import com.buddylabs.pinglide.domain.forwarding.TestMessageOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TestMessageActionTest {
    @Test
    fun successExpiresAtTheRecommendedTimeoutAfterDelivery() =
        assertNoticeLifetime(TestMessageOutcome("Laptop", DeliveryResult.Received))

    @Test
    fun offlineFeedbackExpiresAtTheRecommendedTimeoutAfterDelivery() =
        assertNoticeLifetime(TestMessageOutcome("Laptop", DeliveryResult.Offline))

    @Test
    fun acknowledgmentTimeoutFeedbackExpiresAtTheRecommendedTimeoutAfterDelivery() =
        assertNoticeLifetime(TestMessageOutcome("Laptop", DeliveryResult.AckTimeout))

    @Test
    fun uncertainFeedbackExpiresAtTheRecommendedTimeoutAfterDelivery() =
        assertNoticeLifetime(TestMessageOutcome("Laptop", DeliveryResult.Uncertain))

    @Test
    fun sendFailureFeedbackExpiresAtTheRecommendedTimeout() =
        assertNoticeLifetime(TestMessageOutcome("Laptop", DeliveryResult.SendFailed))

    @Test
    fun interruptedFeedbackExpiresAtTheRecommendedTimeout() =
        assertNoticeLifetime(TestMessageOutcome("Laptop", DeliveryResult.Interrupted))

    @Test
    fun requestErrorFeedbackExpiresAtTheRecommendedTimeout() =
        assertNoticeLifetime(TestMessageOutcome("Laptop", DeliveryResult.RequestError))

    @Test
    fun noTargetFeedbackExpiresAtTheRecommendedTimeout() =
        assertNoticeLifetime(TestMessageOutcome("Laptop", DeliveryResult.NoKey))

    @Test
    fun expiredLoginFeedbackExpiresAtTheRecommendedTimeout() =
        assertNoticeLifetime(TestMessageOutcome("Laptop", DeliveryResult.LoginRequired))

    @Test
    fun priorUncertaintyUsesUnconfirmedNoticeInsteadOfDefiniteFailure() {
        for (result in listOf(
            DeliveryResult.Offline,
            DeliveryResult.InvalidPairing,
            DeliveryResult.LoginRequired
        )) {
            val outcome = TestMessageOutcome("Laptop", result, priorUncertainty = true)
            assertEquals(R.string.home_test_uncertain_notice, outcome.detailsNoticeLabel)
        }
        val timeout =
            TestMessageOutcome("Laptop", DeliveryResult.AckTimeout, priorUncertainty = true)
        assertEquals(R.string.home_test_ack_timeout_notice, timeout.detailsNoticeLabel)
    }

    @Test
    fun renewedAccessUsesFailedUploadNotice() {
        val outcome = TestMessageOutcome("Laptop", DeliveryResult.AccessRefreshed)
        assertEquals(R.string.pairing_test_access_refreshed, outcome.detailsNoticeLabel)
    }

    @Test
    fun confirmedRemovalExpiresAtTheRecommendedTimeoutAfterDelivery() = assertNoticeLifetime(
        TestMessageOutcome("Laptop", DeliveryResult.InvalidPairing, pairingRemoved = true)
    )

    private fun assertNoticeLifetime(outcome: TestMessageOutcome) = runTest {
        val delivery = CompletableDeferred<TestMessageOutcome>()
        val action = TestMessageAction(this) { delivery.await() }
        action.enter("laptop")
        action.send(5_000L)
        advanceTimeBy(6_000L)
        assertTrue(action.state.value.pending)

        delivery.complete(outcome)
        runCurrent()
        advanceTimeBy(4_999L)
        runCurrent()
        assertEquals(outcome, action.state.value.outcome)

        advanceTimeBy(1L)
        runCurrent()
        assertNull(action.state.value.outcome)
    }
}
