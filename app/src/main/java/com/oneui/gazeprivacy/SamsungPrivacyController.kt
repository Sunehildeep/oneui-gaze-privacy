package com.oneui.gazeprivacy

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object SamsungPrivacyController {
    private const val TAG = "GazePrivacySys"
    private const val TOKEN_KEY = "gaze_privacy"

    const val KEY_PD_MAIN_ENABLED = "pd_main_enabled"
    const val KEY_PD_ACTIVATE_STATUS = "pd_activate_status"
    const val KEY_PD_MANUAL_ENABLED = "pd_manual_enabled"
    const val KEY_PRIVACY_LEVEL = "privacy_display_level"
    const val KEY_QUICKSTAR_HIDE_ONGOING_CHIP = "quickstar_indicator_hide_ongoing_chip"
    const val KEY_QUICKSTAR_HIDE_PRIVACY_CHIP = "quickstar_indicator_hide_privacy_chip"

    private val rootExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun isPrivacyDisplayActive(context: Context): Boolean {
        val resolver = context.contentResolver
        return Settings.System.getInt(resolver, KEY_PD_ACTIVATE_STATUS, 0) == 1
    }

    fun isMainPrivacyEnabled(context: Context): Boolean =
        Settings.System.getInt(context.contentResolver, KEY_PD_MAIN_ENABLED, 0) == 1

    fun getPrivacyLevel(context: Context): Int =
        Settings.System.getInt(context.contentResolver, KEY_PRIVACY_LEVEL, 0)

    fun isQuickStarHidingChips(context: Context): Boolean =
        Settings.Secure.getInt(context.contentResolver, KEY_QUICKSTAR_HIDE_ONGOING_CHIP, 1) == 0

    fun checkRootAccess(): Boolean = runRootCommand("id")

    fun enableHardwarePrivacy(
        context: Context,
        strength: PrivacyStrength,
        prefs: Prefs,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        rootExecutor.execute {
            if (isPrivacyDisplayActive(appCtx)) {
                val alreadyOwned = prefs.autoEnabledPrivacy
                Log.i(
                    TAG,
                    if (alreadyOwned) {
                        "enableHardwarePrivacy skipped: Privacy Display already active (owned)"
                    } else {
                        "enableHardwarePrivacy skipped: Privacy Display already active (external)"
                    }
                )
                onDone?.let { cb -> mainHandler.post { cb(alreadyOwned) } }
                return@execute
            }
            val prefix = if (strength != PrivacyStrength.FOLLOW_SAMSUNG) {
                if (prefs.savedPrivacyLevel < 0) {
                    prefs.savedPrivacyLevel = getPrivacyLevel(appCtx)
                }
                "settings put system $KEY_PRIVACY_LEVEL ${strength.levelValue}; "
            } else {
                ""
            }
            val cmd = "${prefix}cmd window pd token acquire on $TOKEN_KEY"
            val ok = runRootCommand(cmd, expectedOutput = "Acquired privacy display token")
            prefs.autoEnabledPrivacy = ok
            Log.i(TAG, "enableHardwarePrivacy strength=${strength.id} ok=$ok")
            onDone?.let { cb -> mainHandler.post { cb(ok) } }
        }
    }

    fun disableHardwarePrivacyIfOwned(
        context: Context,
        prefs: Prefs,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        rootExecutor.execute {
            if (!prefs.autoEnabledPrivacy) {
                onDone?.let { cb -> mainHandler.post { cb(false) } }
                return@execute
            }
            val savedLevel = prefs.savedPrivacyLevel
            val restoreCmd = if (savedLevel >= 0) {
                "; settings put system $KEY_PRIVACY_LEVEL $savedLevel"
            } else {
                ""
            }
            val cmd = "cmd window pd token release $TOKEN_KEY$restoreCmd"
            val ok = runRootCommand(cmd, expectedOutput = "Released privacy display token")
            prefs.savedPrivacyLevel = -1
            prefs.autoEnabledPrivacy = false
            Log.i(TAG, "disableHardwarePrivacyIfOwned ok=$ok restoredLevel=$savedLevel")
            onDone?.let { cb -> mainHandler.post { cb(ok) } }
        }
    }

    fun handOffToManualPrivacy(
        prefs: Prefs,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        rootExecutor.execute {
            val ok = runRootCommand(
                "cmd window pd manual on; cmd window pd token release $TOKEN_KEY",
                expectedOutput = "Released privacy display token"
            )
            prefs.autoEnabledPrivacy = false
            prefs.savedPrivacyLevel = -1
            Log.i(TAG, "handOffToManualPrivacy ok=$ok")
            onDone?.let { cb -> mainHandler.post { cb(ok) } }
        }
    }

    fun enableQuickStarOngoingChipRoot(): Boolean {
        return runRootCommand("settings put secure $KEY_QUICKSTAR_HIDE_ONGOING_CHIP 1")
    }

    fun applyPrivacyChipSuppression(context: Context, prefs: Prefs) {
        val appCtx = context.applicationContext
        rootExecutor.execute {
            val current = Settings.Secure.getInt(appCtx.contentResolver, KEY_QUICKSTAR_HIDE_PRIVACY_CHIP, 1)
            if (!prefs.privacyChipOverridden) {
                prefs.savedPrivacyChipVal = current
            }
            if (current != 0) {
                val ok = runRootCommand("settings put secure $KEY_QUICKSTAR_HIDE_PRIVACY_CHIP 0")
                if (ok) {
                    prefs.privacyChipOverridden = true
                }
                Log.i(TAG, "applyPrivacyChipSuppression ok=$ok prev=$current")
            } else if (!prefs.privacyChipOverridden) {
                prefs.privacyChipOverridden = true
            }
        }
    }

    fun restorePrivacyChipIfOwned(prefs: Prefs) {
        rootExecutor.execute {
            if (!prefs.privacyChipOverridden) {
                return@execute
            }
            val restore = if (prefs.savedPrivacyChipVal in 0..1) prefs.savedPrivacyChipVal else 1
            val ok = runRootCommand("settings put secure $KEY_QUICKSTAR_HIDE_PRIVACY_CHIP $restore")
            prefs.privacyChipOverridden = false
            prefs.savedPrivacyChipVal = -1
            Log.i(TAG, "restorePrivacyChipIfOwned ok=$ok restored=$restore")
        }
    }

    fun runRootCommand(cmd: String, expectedOutput: String? = null): Boolean {
        return try {
            val proc = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(3, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                Log.w(TAG, "Root command timed out: $cmd")
                false
            } else {
                val out = try {
                    proc.inputStream.bufferedReader().readText().trim()
                } catch (_: Throwable) {
                    ""
                }
                val code = proc.exitValue()
                val matched = expectedOutput != null && out.contains(expectedOutput)
                val ok = code == 0 || matched
                if (!ok) {
                    Log.w(TAG, "Root command exit=$code cmd=$cmd out=$out")
                }
                ok
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Root command failed: $cmd", t)
            false
        }
    }
}
