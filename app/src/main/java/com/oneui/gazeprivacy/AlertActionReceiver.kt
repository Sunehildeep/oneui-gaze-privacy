package com.oneui.gazeprivacy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class AlertActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_DISMISS_ALERT -> {
                GazeNotificationManager.cancelPeepAlert(context)
                val prefs = Prefs(context)
                SamsungPrivacyController.disableHardwarePrivacyIfOwned(context, prefs)
                if (LiveServiceState.serviceRunning) {
                    context.startService(
                        Intent(context, GazeMonitorService::class.java).setAction(GazeMonitorService.ACTION_CLEAR_PEEP)
                    )
                }
            }
            ACTION_KEEP_PRIVACY_ON -> {
                val prefs = Prefs(context)
                SamsungPrivacyController.handOffToManualPrivacy(prefs)
                GazeNotificationManager.cancelPeepAlert(context)
                if (LiveServiceState.serviceRunning) {
                    context.startService(
                        Intent(context, GazeMonitorService::class.java).setAction(GazeMonitorService.ACTION_CLEAR_PEEP)
                    )
                }
            }
            ACTION_ENABLE_PRIVACY_NOW -> {
                val prefs = Prefs(context)
                SamsungPrivacyController.enableHardwarePrivacy(context, prefs.privacyStrength, prefs) { ok ->
                    if (LiveServiceState.serviceRunning) {
                        context.startService(
                            Intent(context, GazeMonitorService::class.java).setAction(GazeMonitorService.ACTION_REFRESH_POLICY)
                        )
                    } else if (ok) {
                        GazeNotificationManager.showPeepAlert(
                            context = context,
                            faceCount = 2,
                            privacyDisplayEnabled = true,
                            isTest = false
                        )
                    }
                }
            }
            ACTION_STOP_SERVICE -> {
                Prefs(context).enabled = false
                context.stopService(Intent(context, GazeMonitorService::class.java))
            }
        }
    }

    companion object {
        const val ACTION_DISMISS_ALERT = "com.oneui.gazeprivacy.ACTION_DISMISS_ALERT"
        const val ACTION_KEEP_PRIVACY_ON = "com.oneui.gazeprivacy.ACTION_KEEP_PRIVACY_ON"
        const val ACTION_ENABLE_PRIVACY_NOW = "com.oneui.gazeprivacy.ACTION_ENABLE_PRIVACY_NOW"
        const val ACTION_STOP_SERVICE = "com.oneui.gazeprivacy.ACTION_STOP_SERVICE"
    }
}
