package com.buddylabs.pinglide.app

import android.Manifest
import android.app.Application
import android.app.Service
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.runner.AndroidJUnitRunner
import com.buddylabs.pinglide.domain.forwarding.SmsForwarding

class PinGlideTestRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application =
        super.newApplication(cl, TestPinGlideApplication::class.java.name, context)
}

class TestPinGlideApplication : PinGlideApplication() {
    @Volatile
    var denyNotifications = false

    override fun checkSelfPermission(permission: String): Int =
        if (denyNotifications && permission == Manifest.permission.POST_NOTIFICATIONS) {
            PackageManager.PERMISSION_DENIED
        } else {
            super.checkSelfPermission(permission)
        }

    @Volatile
    var forwardingOverride: (() -> SmsForwarding)? = null

    @Volatile
    var foregroundStopObserver: ((Int) -> Unit)? = null

    override val smsForwarding: SmsForwarding
        get() = forwardingOverride?.invoke() ?: super.smsForwarding

    override fun stopSmsForeground(service: Service, flags: Int) {
        super.stopSmsForeground(service, flags)
        foregroundStopObserver?.invoke(flags)
    }
}
