package com.buddylabs.pinglide.platform.sms

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.app.MainActivity
import com.buddylabs.pinglide.app.PinGlideApplication
import com.buddylabs.pinglide.domain.forwarding.SmsForwarding

internal object SmsLoginAlert {
    private const val CHANNEL = "sms_login"
    const val ID = 2

    @Synchronized
    fun show(app: PinGlideApplication, forwarding: SmsForwarding, session: Long) {
        if (forwarding.intakeSession() != session) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val context = app.notificationContext()
        val manager = app.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.sms_alert_channel),
                NotificationManager.IMPORTANCE_HIGH
            )
        )
        val home = Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_sms)
            .setContentTitle(context.getString(R.string.sms_login_title))
            .setContentText(context.getString(R.string.sms_login_message))
            .setContentIntent(
                PendingIntent.getActivity(app, ID, home, PendingIntent.FLAG_IMMUTABLE)
            )
            .setAutoCancel(true)
            .setLocalOnly(true)
            .build()
        try {
            manager.notify(ID, notification)
        } catch (_: SecurityException) {
            // Notification access can change between the permission check and posting.
        }
    }

    @Synchronized
    fun clear(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(ID)
    }
}
