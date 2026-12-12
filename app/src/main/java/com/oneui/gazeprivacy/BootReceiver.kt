package com.oneui.gazeprivacy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val prefs = Prefs(context)
            // Recover from abrupt reboot while auto-privacy was active.
            if (prefs.autoEnabledPrivacy) {
                SamsungPrivacyController.disableHardwarePrivacyIfOwned(context, prefs)
            }
            if (prefs.privacyChipOverridden) {
                SamsungPrivacyController.restorePrivacyChipIfOwned(prefs)
            }
            // Android 14+ blocks FGS type camera from BOOT_COMPLETED (throws ForegroundServiceStartNotAllowedException).
            val skipBootStart = action == Intent.ACTION_BOOT_COMPLETED && Build.VERSION.SDK_INT >= 34
            if (!skipBootStart && prefs.enabled && prefs.startOnBoot) {
                try {
                    GazeMonitorService.start(context)
                } catch (_: Throwable) {
                }
            }
        }
    }
}
