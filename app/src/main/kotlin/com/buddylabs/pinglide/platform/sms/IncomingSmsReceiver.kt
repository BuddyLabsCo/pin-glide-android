package com.buddylabs.pinglide.platform.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Telephony
import com.buddylabs.pinglide.app.PinGlideApplication
import com.buddylabs.pinglide.platform.permissions.SetupPermissions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

open class IncomingSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION ||
            !SetupPermissions(context).smsGranted
        ) {
            return
        }
        val forwarding = (context.applicationContext as PinGlideApplication).smsForwarding
        val session = forwarding.intakeSession() ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (!forwarding.canIntake(session)) return@launch
                val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
                    .mapNotNull { message ->
                        message?.messageBody?.let { body ->
                            Bundle().apply {
                                putString(SmsForwardingService.BODY, body)
                                putLong(SmsForwardingService.RECEIVED_AT, message.timestampMillis)
                            }
                        }
                    }
                if (messages.isEmpty() || forwarding.intakeSession() != session) return@launch
                context.startForegroundService(
                    Intent(context, SmsForwardingService::class.java)
                        .putExtra(SmsForwardingService.INTAKE_PROCESS, forwarding.intakeProcessId)
                        .putExtra(SmsForwardingService.INTAKE_SESSION, session)
                        .putParcelableArrayListExtra(
                            SmsForwardingService.MESSAGES,
                            ArrayList(messages)
                        )
                )
            } catch (_: RuntimeException) {
                return@launch
            } finally {
                pending.finish()
            }
        }
    }
}
