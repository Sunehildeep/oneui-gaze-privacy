package com.oneui.gazeprivacy

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Process

class ForegroundAppMonitor(private val context: Context) {
    private val usageStatsManager =
        context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
    private val appOpsManager =
        context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager

    private var lastKnownPackage: String? = null

    fun hasUsageStatsPermission(): Boolean {
        val mode = appOpsManager.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun getCurrentForegroundPackage(): String? {
        if (!hasUsageStatsPermission()) {
            return lastKnownPackage
        }

        val now = System.currentTimeMillis()
        val events = usageStatsManager.queryEvents(now - 60_000L, now)
        val event = UsageEvents.Event()
        var latestPkg: String? = null
        var latestTs = -1L

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val isForegroundEvent =
                event.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                    event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
            if (isForegroundEvent && event.timeStamp >= latestTs) {
                latestTs = event.timeStamp
                latestPkg = event.packageName
            }
        }

        if (latestPkg != null) {
            lastKnownPackage = latestPkg
            return latestPkg
        }

        if (lastKnownPackage != null) {
            return lastKnownPackage
        }

        val stats = usageStatsManager.queryUsageStats(
            UsageStatsManager.INTERVAL_DAILY,
            now - 3_600_000L,
            now
        )
        val top = stats?.maxByOrNull { it.lastTimeUsed }
        if (top != null && top.lastTimeUsed > 0L) {
            lastKnownPackage = top.packageName
        }
        return lastKnownPackage
    }

    fun getAppLabel(packageName: String?): String {
        if (packageName.isNullOrBlank()) return "Unknown"
        return try {
            val pm = context.packageManager
            val info: ApplicationInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            packageName
        }
    }

    companion object {
        private val CAMERA_PACKAGES = setOf(
            "com.sec.android.app.camera",
            "com.android.camera",
            "com.android.camera2",
            "com.google.android.GoogleCamera",
            "org.codeaurora.snapcam"
        )

        fun isCameraPackage(packageName: String?): Boolean {
            return packageName != null && CAMERA_PACKAGES.contains(packageName)
        }
    }
}
