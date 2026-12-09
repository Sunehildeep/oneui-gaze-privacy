package com.oneui.gazeprivacy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

object GazeNotificationManager {
    const val CHANNEL_SERVICE = "gaze_monitor_service"
    const val CHANNEL_PEEP_ALERT = "gaze_peep_alert"

    const val NOTIF_ID_SERVICE = 1001
    const val NOTIF_ID_PEEP_ALERT = 1002

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return

        if (nm.getNotificationChannel(CHANNEL_SERVICE) == null) {
            val serviceChannel = NotificationChannel(
                CHANNEL_SERVICE,
                "Gaze Monitor Background Service",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Shows when Gaze Privacy front-camera monitoring is running"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(serviceChannel)
        }

        if (nm.getNotificationChannel(CHANNEL_PEEP_ALERT) == null) {
            val alertChannel = NotificationChannel(
                CHANNEL_PEEP_ALERT,
                "Peep Detection Live Alert",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Live Notification pill shown when another person looks at your screen"
                setShowBadge(true)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(alertChannel)
        }
    }

    fun canPostPromoted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        return try {
            nm.canPostPromotedNotifications()
        } catch (_: Throwable) {
            false
        }
    }

    fun buildServiceNotification(context: Context, subtitle: String): Notification {
        ensureChannels(context)
        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getBroadcast(
            context,
            1,
            Intent(context, AlertActionReceiver::class.java).setAction(AlertActionReceiver.ACTION_STOP_SERVICE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return Notification.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_eye_shield)
            .setContentTitle("Gaze Privacy active")
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(
                    null,
                    "Turn off",
                    stopIntent
                ).build()
            )
            .build()
    }

    fun updateServiceNotification(context: Context, subtitle: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID_SERVICE, buildServiceNotification(context, subtitle))
    }

    fun showPeepAlert(
        context: Context,
        faceCount: Int,
        privacyDisplayEnabled: Boolean,
        isTest: Boolean,
        confidencePercent: Int = 0
    ) {
        ensureChannels(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return

        val openIntent = PendingIntent.getActivity(
            context,
            10,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val dismissIntent = PendingIntent.getBroadcast(
            context,
            11,
            Intent(context, AlertActionReceiver::class.java).setAction(AlertActionReceiver.ACTION_DISMISS_ALERT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val togglePrivacyIntent = PendingIntent.getBroadcast(
            context,
            12,
            Intent(context, AlertActionReceiver::class.java).setAction(
                if (privacyDisplayEnabled) {
                    AlertActionReceiver.ACTION_KEEP_PRIVACY_ON
                } else {
                    AlertActionReceiver.ACTION_ENABLE_PRIVACY_NOW
                }
            ),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title = "Someone is peeking"
        val body = if (privacyDisplayEnabled) {
            if (confidencePercent > 0) {
                "Privacy Display on • $confidencePercent% gaze ($faceCount faces)"
            } else {
                "Privacy Display on"
            }
        } else {
            "Tap to turn on Privacy Display"
        }
        val shortChip = if (privacyDisplayEnabled) "Shield" else "Peep!"

        val builder = Notification.Builder(context, CHANNEL_PEEP_ALERT)
            .setSmallIcon(R.drawable.ic_peep_alert)
            .setContentTitle(title)
            .setContentText(body)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setColor(0xFFDC2626.toInt())
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(
                    null,
                    if (privacyDisplayEnabled) "Keep On" else "Shield",
                    togglePrivacyIntent
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    null,
                    "Dismiss",
                    dismissIntent
                ).build()
            )

        if (Build.VERSION.SDK_INT >= 36) {
            builder.setRequestPromotedOngoing(true)
            builder.setShortCriticalText(shortChip)
        }

        nm.notify(NOTIF_ID_PEEP_ALERT, builder.build())
    }

    fun cancelPeepAlert(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel(NOTIF_ID_PEEP_ALERT)
    }
}
