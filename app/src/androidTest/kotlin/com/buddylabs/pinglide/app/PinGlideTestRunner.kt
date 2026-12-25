package com.buddylabs.pinglide.app

import android.app.Application
import android.app.Service
import android.content.Context
import androidx.test.runner.AndroidJUnitRunner
import com.buddylabs.pinglide.domain.forwarding.DeliveryResult
import com.buddylabs.pinglide.domain.forwarding.SmsForwarding

class PinGlideTestRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application =
        super.newApplication(cl, TestPinGlideApplication::class.java.name, context)
}

class TestPinGlideApplication : PinGlideApplication() {
    @Volatile
    var forwardingOverride: (() -> SmsForwarding)? = null

    @Volatile
    var foregroundStopObserver: ((Int) -> Unit)? = null

    @Volatile
    var observeSmsDelivery: ((String, String, String, DeliveryResult) -> Unit)? = null

    override val smsForwarding: SmsForwarding
        get() = forwardingOverride?.invoke() ?: super.smsForwarding

    override fun smsDeliveryObserver(body: String) = observeSmsDelivery?.let { observe ->
        { pairingId: String, receiverId: String, result: DeliveryResult ->
            observe(body, pairingId, receiverId, result)
        }
    }

    override fun stopSmsForeground(service: Service, flags: Int) {
        super.stopSmsForeground(service, flags)
        foregroundStopObserver?.invoke(flags)
    }
}
