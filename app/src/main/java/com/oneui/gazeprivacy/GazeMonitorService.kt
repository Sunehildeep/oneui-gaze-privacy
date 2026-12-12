package com.oneui.gazeprivacy

import android.Manifest
import android.app.KeyguardManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.Settings
import android.service.quicksettings.TileService
import android.util.Log
import java.util.concurrent.CopyOnWriteArraySet

object LiveServiceState {
    interface Listener {
        fun onStateChanged()
    }

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile var serviceRunning: Boolean = false
    @Volatile var cameraState: GazeCameraMonitor.CameraState = GazeCameraMonitor.CameraState.IDLE
    @Volatile var statusText: String = "Off"
    @Volatile var currentFaces: Int = 0
    @Volatile var activePeepers: Int = 0
    @Volatile var ignoredFaces: Int = 0
    @Volatile var peepConfidence: Int = 0
    @Volatile var peepActive: Boolean = false
    @Volatile var foregroundApp: String? = null
    @Volatile var cameraDetail: String? = null
    @Volatile var cameraTestActive: Boolean = false
    @Volatile private var lastTileSummary: String? = null

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun notifyChanged(context: Context) {
        mainHandler.post {
            for (l in listeners) {
                l.onStateChanged()
            }
            val summary = "$serviceRunning|$peepActive|$cameraState|$statusText"
            if (summary != lastTileSummary) {
                lastTileSummary = summary
                try {
                    TileService.requestListeningState(
                        context.applicationContext,
                        ComponentName(context.applicationContext, GazePrivacyTileService::class.java)
                    )
                } catch (_: Throwable) {
                }
            }
        }
    }
}

class GazeMonitorService : Service(), GazeCameraMonitor.Listener {

    private lateinit var prefs: Prefs
    private lateinit var foregroundMonitor: ForegroundAppMonitor
    private lateinit var cameraMonitor: GazeCameraMonitor
    private lateinit var powerManager: PowerManager
    private lateinit var keyguardManager: KeyguardManager
    private lateinit var vibratorManager: VibratorManager

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastForegroundPollTime = 0L
    private var cachedForegroundPkg: String? = null
    private var syntheticTestActive = false
    private var triggerPending = false
    private var cooldownPending = false
    private var lastNotifiedStatusText: String? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            evaluateSensingPolicy()
            mainHandler.postDelayed(this, POLICY_POLL_INTERVAL_MS)
        }
    }

    private val triggerPeepRunnable = Runnable {
        triggerPending = false
        val peepers = LiveServiceState.activePeepers
        if (peepers >= 1) {
            activatePeepProtection(
                faceCount = LiveServiceState.currentFaces.coerceAtLeast(2),
                confidencePercent = LiveServiceState.peepConfidence,
                isTest = false
            )
        }
    }

    private val clearPeepRunnable = Runnable {
        cooldownPending = false
        syntheticTestActive = false
        clearPeepProtection(updateText = true)
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    mainHandler.removeCallbacks(pollRunnable)
                    mainHandler.removeCallbacks(triggerPeepRunnable)
                    mainHandler.removeCallbacks(clearPeepRunnable)
                    triggerPending = false
                    cooldownPending = false
                    syntheticTestActive = false
                    clearPeepProtection(updateText = false)
                    cameraMonitor.stopMonitoring()
                    LiveServiceState.statusText = "Paused (screen off)"
                    LiveServiceState.notifyChanged(this@GazeMonitorService)
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    mainHandler.removeCallbacks(pollRunnable)
                    mainHandler.post(pollRunnable)
                }
            }
        }
    }

    private val settingsObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            if (powerManager.isInteractive) {
                evaluateSensingPolicy()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        foregroundMonitor = ForegroundAppMonitor(this)
        cameraMonitor = GazeCameraMonitor(this, prefs, this)
        powerManager = getSystemService(PowerManager::class.java)
        keyguardManager = getSystemService(KeyguardManager::class.java)
        vibratorManager = getSystemService(VibratorManager::class.java)

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        registerReceiver(screenReceiver, filter)

        contentResolver.registerContentObserver(
            Settings.System.getUriFor(SamsungPrivacyController.KEY_PD_ACTIVATE_STATUS),
            false,
            settingsObserver
        )
        contentResolver.registerContentObserver(
            Settings.System.getUriFor(SamsungPrivacyController.KEY_PD_MAIN_ENABLED),
            false,
            settingsObserver
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            LiveServiceState.serviceRunning = false
            LiveServiceState.statusText = "Missing Camera permission"
            LiveServiceState.notifyChanged(this)
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = GazeNotificationManager.buildServiceNotification(this, "Initializing front sensor...")
        try {
            startForeground(
                GazeNotificationManager.NOTIF_ID_SERVICE,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            )
        } catch (ex: Exception) {
            Log.w("GazeMonitorService", "Camera FGS blocked by OS (${ex.javaClass.simpleName})", ex)
            LiveServiceState.serviceRunning = false
            LiveServiceState.statusText = "Open app or Quick Settings tile to resume"
            LiveServiceState.notifyChanged(this)
            stopSelf()
            return START_NOT_STICKY
        }

        LiveServiceState.serviceRunning = true
        val needPrivacyChipDelay = prefs.skipCameraChipAnim && !prefs.privacyChipOverridden
        if (prefs.skipCameraChipAnim) {
            SamsungPrivacyController.applyPrivacyChipSuppression(this, prefs)
        } else {
            SamsungPrivacyController.restorePrivacyChipIfOwned(prefs)
        }
        when (intent?.action) {
            ACTION_SIMULATE_PEEP -> triggerSyntheticPeepTest()
            ACTION_REFRESH_POLICY -> cameraMonitor.refreshPolicy()
            ACTION_CLEAR_PEEP -> {
                mainHandler.removeCallbacks(triggerPeepRunnable)
                mainHandler.removeCallbacks(clearPeepRunnable)
                triggerPending = false
                cooldownPending = false
                syntheticTestActive = false
                clearPeepProtection(updateText = true)
            }
        }

        mainHandler.removeCallbacks(pollRunnable)
        if (powerManager.isInteractive) {
            mainHandler.postDelayed(pollRunnable, if (needPrivacyChipDelay) 180L else 0L)
        } else {
            pauseCameraWithReason("Paused (screen off)")
        }
        return START_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.removeCallbacks(triggerPeepRunnable)
        mainHandler.removeCallbacks(clearPeepRunnable)
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Throwable) {
        }
        try {
            contentResolver.unregisterContentObserver(settingsObserver)
        } catch (_: Throwable) {
        }

        cameraMonitor.destroy()
        clearPeepProtection(updateText = false)
        SamsungPrivacyController.restorePrivacyChipIfOwned(prefs)

        LiveServiceState.serviceRunning = false
        LiveServiceState.cameraState = GazeCameraMonitor.CameraState.IDLE
        LiveServiceState.currentFaces = 0
        LiveServiceState.activePeepers = 0
        LiveServiceState.ignoredFaces = 0
        LiveServiceState.peepConfidence = 0
        LiveServiceState.peepActive = false
        LiveServiceState.cameraDetail = null
        LiveServiceState.statusText = "Off"
        LiveServiceState.notifyChanged(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onGazeAnalysis(
        totalFaces: Int,
        activePeepers: Int,
        ignoredFaces: Int,
        maxPeepConfidence: Int
    ) {
        LiveServiceState.currentFaces = totalFaces
        LiveServiceState.activePeepers = activePeepers
        LiveServiceState.ignoredFaces = ignoredFaces
        LiveServiceState.peepConfidence = maxPeepConfidence
        if (syntheticTestActive) {
            LiveServiceState.notifyChanged(this)
            return
        }

        if (activePeepers >= 1) {
            if (cooldownPending) {
                mainHandler.removeCallbacks(clearPeepRunnable)
                cooldownPending = false
            }
            if (!LiveServiceState.peepActive && !triggerPending) {
                val debounce = prefs.debounceMs
                if (debounce <= 0L) {
                    activatePeepProtection(
                        faceCount = totalFaces.coerceAtLeast(2),
                        confidencePercent = maxPeepConfidence,
                        isTest = false
                    )
                } else {
                    triggerPending = true
                    mainHandler.postDelayed(triggerPeepRunnable, debounce)
                }
            }
        } else {
            if (triggerPending) {
                mainHandler.removeCallbacks(triggerPeepRunnable)
                triggerPending = false
            }
            if (LiveServiceState.peepActive && !cooldownPending) {
                cooldownPending = true
                mainHandler.postDelayed(clearPeepRunnable, prefs.cooldownMs)
            }
        }

        updateStatusSummary()
        LiveServiceState.notifyChanged(this)
    }

    override fun onCameraStateChanged(state: GazeCameraMonitor.CameraState, detail: String?) {
        LiveServiceState.cameraState = state
        LiveServiceState.cameraDetail = detail
        updateStatusSummary()
        LiveServiceState.notifyChanged(this)
    }

    private fun triggerSyntheticPeepTest() {
        syntheticTestActive = true
        mainHandler.removeCallbacks(triggerPeepRunnable)
        mainHandler.removeCallbacks(clearPeepRunnable)
        triggerPending = false
        cooldownPending = true
        activatePeepProtection(faceCount = 2, confidencePercent = 94, isTest = true)
        mainHandler.postDelayed(clearPeepRunnable, 5000L)
    }

    private fun evaluateSensingPolicy() {
        if (!prefs.enabled && !syntheticTestActive) {
            stopSelf()
            return
        }

        if (!powerManager.isInteractive) {
            pauseCameraWithReason("Paused (screen off)")
            return
        }

        if (keyguardManager.isKeyguardLocked) {
            pauseCameraWithReason("Paused on lock screen")
            return
        }

        if (LiveServiceState.cameraTestActive) {
            pauseCameraWithReason("Paused for Live Camera Test")
            return
        }

        if (syntheticTestActive && LiveServiceState.cameraState != GazeCameraMonitor.CameraState.ACTIVE) {
            // Avoid opening the front camera during 5s UI preview so Android's camera dot does not cover the pill.
            return
        }

        val now = System.currentTimeMillis()
        if (now - lastForegroundPollTime >= 900L || cachedForegroundPkg == null) {
            cachedForegroundPkg = foregroundMonitor.getCurrentForegroundPackage()
            lastForegroundPollTime = now
            LiveServiceState.foregroundApp = cachedForegroundPkg
        }
        val fgPkg = cachedForegroundPkg

        if (ForegroundAppMonitor.isCameraPackage(fgPkg)) {
            pauseCameraWithReason("Yielded to Camera app")
            return
        }

        when (prefs.triggerMode) {
            TriggerMode.SELECTED_APPS -> {
                val chosen = prefs.selectedPackages
                if (chosen.isEmpty()) {
                    pauseCameraWithReason("Paused (no apps selected)")
                    return
                }
                if (fgPkg == null || !chosen.contains(fgPkg)) {
                    val label = foregroundMonitor.getAppLabel(fgPkg)
                    pauseCameraWithReason("Waiting (current: $label)")
                    return
                }
            }
            TriggerMode.SAMSUNG_PRIVACY_ACTIVE -> {
                if (!SamsungPrivacyController.isPrivacyDisplayActive(this) && !syntheticTestActive) {
                    pauseCameraWithReason("Waiting for Samsung Privacy Display")
                    return
                }
            }
            TriggerMode.ALWAYS_ON -> {
                // Always sense while unlocked and not inside a Camera app.
            }
        }

        cameraMonitor.startMonitoring()
        updateStatusSummary()
        LiveServiceState.notifyChanged(this)
    }

    private fun pauseCameraWithReason(reason: String) {
        cameraMonitor.stopMonitoring()
        if (LiveServiceState.statusText != reason) {
            LiveServiceState.statusText = reason
            updateForegroundNotificationIfChanged(reason)
            LiveServiceState.notifyChanged(this)
        }
    }

    private fun activatePeepProtection(faceCount: Int, confidencePercent: Int, isTest: Boolean) {
        val wasAlreadyPeeping = LiveServiceState.peepActive
        LiveServiceState.peepActive = true

        if (!wasAlreadyPeeping && prefs.vibrateOnPeep) {
            pulseVibration()
        }

        val mode = prefs.reactionMode
        val shouldEnablePrivacy =
            mode == ReactionMode.PRIVACY_AND_ALERT || mode == ReactionMode.PRIVACY_ONLY
        val shouldShowAlert =
            mode == ReactionMode.PRIVACY_AND_ALERT || mode == ReactionMode.ALERT_ONLY

        Log.i("GazeMonitorService", "activatePeepProtection faces=$faceCount conf=$confidencePercent test=$isTest mode=$mode")
        if (shouldEnablePrivacy) {
            SamsungPrivacyController.enableHardwarePrivacy(this, prefs.privacyStrength, prefs) { enabledOk ->
                val privacyNowOn = enabledOk || SamsungPrivacyController.isPrivacyDisplayActive(this)
                if (shouldShowAlert && LiveServiceState.peepActive) {
                    GazeNotificationManager.showPeepAlert(
                        context = this,
                        faceCount = faceCount,
                        privacyDisplayEnabled = privacyNowOn,
                        isTest = isTest,
                        confidencePercent = confidencePercent
                    )
                }
                updateStatusSummary()
                LiveServiceState.notifyChanged(this)
            }
        }

        if (shouldShowAlert) {
            GazeNotificationManager.showPeepAlert(
                context = this,
                faceCount = faceCount,
                privacyDisplayEnabled = shouldEnablePrivacy || SamsungPrivacyController.isPrivacyDisplayActive(this),
                isTest = isTest,
                confidencePercent = confidencePercent
            )
        } else {
            GazeNotificationManager.cancelPeepAlert(this)
        }

        updateStatusSummary()
        LiveServiceState.notifyChanged(this)
    }

    private fun clearPeepProtection(updateText: Boolean) {
        Log.i("GazeMonitorService", "clearPeepProtection updateText=$updateText")
        LiveServiceState.peepActive = false
        SamsungPrivacyController.disableHardwarePrivacyIfOwned(this, prefs)
        GazeNotificationManager.cancelPeepAlert(this)
        if (updateText) {
            updateStatusSummary()
            LiveServiceState.notifyChanged(this)
        }
    }

    private fun updateStatusSummary() {
        val aiTag = if (prefs.aiSensitivity == AiSensitivity.FAST_ISP) "ISP" else "AI"
        val text = when {
            LiveServiceState.peepActive ->
                when {
                    prefs.autoEnabledPrivacy ->
                        "Peep detected (${LiveServiceState.peepConfidence}% gaze) • Privacy Display ON"
                    SamsungPrivacyController.isPrivacyDisplayActive(this) ->
                        "Peep detected (${LiveServiceState.peepConfidence}% gaze) • Privacy Display already ON"
                    else ->
                        "Peep detected (${LiveServiceState.peepConfidence}% gaze) • Live Alert active"
                }
            LiveServiceState.cameraState == GazeCameraMonitor.CameraState.ACTIVE ->
                when {
                    LiveServiceState.ignoredFaces > 0 ->
                        "Watching ($aiTag) • ${LiveServiceState.ignoredFaces} ignored (looking away)"
                    else ->
                        "Watching ($aiTag • ${LiveServiceState.currentFaces} face${if (LiveServiceState.currentFaces == 1) "" else "s"})"
                }
            LiveServiceState.cameraState == GazeCameraMonitor.CameraState.STANDBY ->
                LiveServiceState.cameraDetail ?: "Power saver standby"
            LiveServiceState.cameraState == GazeCameraMonitor.CameraState.OPENING ->
                "Starting front sensor..."
            LiveServiceState.cameraState == GazeCameraMonitor.CameraState.EVICTED_RETRYING ->
                LiveServiceState.cameraDetail ?: "Camera busy; waiting"
            LiveServiceState.cameraState == GazeCameraMonitor.CameraState.UNAVAILABLE ->
                LiveServiceState.cameraDetail ?: "Camera unavailable"
            else -> LiveServiceState.statusText
        }
        LiveServiceState.statusText = text
        updateForegroundNotificationIfChanged(text)
    }

    private fun updateForegroundNotificationIfChanged(text: String) {
        if (text != lastNotifiedStatusText) {
            lastNotifiedStatusText = text
            GazeNotificationManager.updateServiceNotification(this, text)
        }
    }

    private fun pulseVibration() {
        try {
            val vibrator = vibratorManager.defaultVibrator
            vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0L, 55L, 65L, 85L), -1))
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val ACTION_START = "com.oneui.gazeprivacy.ACTION_START"
        const val ACTION_REFRESH_POLICY = "com.oneui.gazeprivacy.ACTION_REFRESH_POLICY"
        const val ACTION_SIMULATE_PEEP = "com.oneui.gazeprivacy.ACTION_SIMULATE_PEEP"
        const val ACTION_CLEAR_PEEP = "com.oneui.gazeprivacy.ACTION_CLEAR_PEEP"

        private const val POLICY_POLL_INTERVAL_MS = 1000L

        fun start(context: Context, action: String = ACTION_START) {
            val intent = Intent(context, GazeMonitorService::class.java).setAction(action)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GazeMonitorService::class.java))
        }
    }
}
