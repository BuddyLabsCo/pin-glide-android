package com.buddylabs.pinglide.platform.sms

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.app.PinGlideApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class SmsForwardingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var operations = 0
    private var latestStartId = 0
    private var stopping = false

    private fun enterForeground(): Boolean {
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    getString(R.string.sms_forwarding_channel),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
            val notification = Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_sms)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.sms_forwarding_active))
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setLocalOnly(true)
                .build()
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
            } else {
                0
            }
            startForeground(NOTIFICATION, notification, type)
            return true
        } catch (_: RuntimeException) {
            return false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        // Every foreground-service start must publish a notification, even if its intake is stale.
        if (!enterForeground()) {
            finishIfIdle()
            return START_NOT_STICKY
        }
        val forwarding = (application as PinGlideApplication).smsForwarding
        val session = intent?.getLongExtra(INTAKE_SESSION, -1L) ?: -1L
        if (intent == null || forwarding.intakeSession() != session ||
            intent.getStringExtra(INTAKE_PROCESS) != forwarding.intakeProcessId
        ) {
            finishIfIdle()
            return START_NOT_STICKY
        }
        val messages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(MESSAGES, Bundle::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra<Bundle>(MESSAGES)
        }
        if (stopping || messages.isNullOrEmpty()) {
            finishIfIdle()
            return START_NOT_STICKY
        }
        operations++
        scope.launch {
            try {
                withTimeout(150_000) {
                    messages.forEach { message ->
                        if (forwarding.intakeSession() != session) return@withTimeout
                        val body = message.getString(BODY) ?: return@forEach
                        forwarding.forward(
                            body,
                            message.getLong(RECEIVED_AT).takeIf {
                                it > 0
                            },
                            session
                        ) {
                            SmsLoginAlert.show(
                                application as PinGlideApplication,
                                forwarding,
                                session
                            )
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@launch
            } finally {
                operations--
                finishIfIdle()
            }
        }
        return START_NOT_STICKY
    }

    private fun finishIfIdle() {
        if (operations == 0 && stopSelfResult(latestStartId)) {
            removeForegroundNotification()
        }
    }

    private fun removeForegroundNotification() =
        (application as PinGlideApplication).stopSmsForeground(this, STOP_FOREGROUND_REMOVE)

    override fun onTimeout(startId: Int) = stopOperations()

    override fun onTimeout(startId: Int, fgsType: Int) = stopOperations()

    private fun stopOperations() {
        stopping = true
        scope.cancel()
        removeForegroundNotification()
        stopSelf()
    }

    override fun onDestroy() {
        stopping = true
        scope.cancel()
        removeForegroundNotification()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val INTAKE_PROCESS = "sms_intake_process"
        const val INTAKE_SESSION = "sms_intake_session"
        const val MESSAGES = "sms_messages"
        const val BODY = "sms_body"
        const val RECEIVED_AT = "sms_received_at"
        internal const val CHANNEL = "sms_forwarding"
        internal const val NOTIFICATION = 1
    }
}
