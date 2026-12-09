package com.oneui.gazeprivacy

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity(), LiveServiceState.Listener {

    private lateinit var prefs: Prefs
    private lateinit var foregroundMonitor: ForegroundAppMonitor
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var rootScroll: ScrollView
    private lateinit var bannerContainer: LinearLayout
    private lateinit var masterSwitch: Switch
    private lateinit var masterSubtitle: TextView
    private lateinit var statusDot: View
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var testButton: TextView

    private lateinit var reactionValueView: TextView
    private lateinit var strengthValueView: TextView
    private lateinit var triggerValueView: TextView
    private lateinit var selectedAppsRow: LinearLayout
    private lateinit var selectedAppsValueView: TextView
    private lateinit var aiSensitivityValueView: TextView
    private lateinit var scanProfileValueView: TextView
    private lateinit var skipCameraChipSwitch: Switch
    private lateinit var debounceValueView: TextView
    private lateinit var cooldownValueView: TextView
    private lateinit var vibrateSwitch: Switch
    private lateinit var bootSwitch: Switch

    private var localTestRunnable: Runnable? = null
    private var rootAvailable: Boolean? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        foregroundMonitor = ForegroundAppMonitor(this)
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        LiveServiceState.addListener(this)
        if (prefs.enabled && !LiveServiceState.serviceRunning && hasPermission(Manifest.permission.CAMERA)) {
            GazeMonitorService.start(this)
        }
        refreshAll()
        recheckRootAsync(showToast = false)
    }

    override fun onPause() {
        LiveServiceState.removeListener(this)
        super.onPause()
    }

    override fun onDestroy() {
        localTestRunnable?.let { mainHandler.removeCallbacks(it) }
        super.onDestroy()
    }

    override fun onStateChanged() {
        refreshStatusCard()
        refreshMasterRow()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshBanners()
        if (requestCode == REQ_CAMERA &&
            grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED &&
            prefs.enabled
        ) {
            GazeMonitorService.start(this)
        } else if (requestCode == REQ_CAMERA_TEST &&
            grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        ) {
            startActivity(Intent(this, CameraTestActivity::class.java))
        }
    }

    private fun buildUi() {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.window_bg))
            setPadding(dp(16), dp(24), dp(16), dp(32))
        }

        // One UI style top header
        val headerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(18), dp(8), dp(20))
        }
        val appTitle = TextView(this).apply {
            text = "Gaze Privacy"
            setTextColor(getColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val appDesc = TextView(this).apply {
            text = "Automatic peep detection powered by Samsung Privacy Display"
            setTextColor(getColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(4), 0, 0)
        }
        headerBox.addView(appTitle)
        headerBox.addView(appDesc)
        outer.addView(headerBox)

        // Setup & Permission warning banners container
        bannerContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        outer.addView(bannerContainer)

        // Master Protection Toggle Card
        val masterCard = createCard()
        val masterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(18), dp(18), dp(18))
            isClickable = true
            isFocusable = true
        }
        val masterTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
        }
        val masterLabel = TextView(this).apply {
            text = "Gaze protection"
            setTextColor(getColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        masterSubtitle = TextView(this).apply {
            setTextColor(getColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(2), 0, 0)
        }
        masterTextCol.addView(masterLabel)
        masterTextCol.addView(masterSubtitle)

        masterSwitch = Switch(this).apply {
            isChecked = prefs.enabled
            styleSwitch(this)
            setOnCheckedChangeListener { _, checked ->
                if (checked && !hasPermission(Manifest.permission.CAMERA)) {
                    isChecked = false
                    requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
                    return@setOnCheckedChangeListener
                }
                prefs.enabled = checked
                if (checked) {
                    if (Build.VERSION.SDK_INT >= 33 && !hasPermission(Manifest.permission.POST_NOTIFICATIONS)) {
                        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
                    }
                    GazeMonitorService.start(this@MainActivity)
                } else {
                    GazeMonitorService.stop(this@MainActivity)
                }
                refreshMasterRow()
                refreshStatusCard()
            }
        }
        masterRow.setOnClickListener { masterSwitch.toggle() }
        masterRow.addView(masterTextCol)
        masterRow.addView(masterSwitch)
        masterCard.addView(masterRow)
        outer.addView(masterCard, cardLayoutParams())

        // Live Status + Test Card
        val statusCard = createCard()
        val statusPad = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
        }
        val statusTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply {
                marginEnd = dp(10)
            }
        }
        statusTitle = TextView(this).apply {
            setTextColor(getColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        statusTopRow.addView(statusDot)
        statusTopRow.addView(statusTitle)

        statusDetail = TextView(this).apply {
            setTextColor(getColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(6), 0, dp(14))
        }

        testButton = TextView(this).apply {
            text = "Test Peep Alert (5s)"
            setTextColor(getColor(R.color.accent_text))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_btn_primary)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            isClickable = true
            isFocusable = true
            setOnClickListener { runPeepTest() }
        }

        val liveTestButton = TextView(this).apply {
            text = "Live Camera Test (Face + Simulated Peep)"
            setTextColor(getColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_btn_secondary)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
            }
            setOnClickListener { openCameraTest() }
        }

        statusPad.addView(statusTopRow)
        statusPad.addView(statusDetail)
        statusPad.addView(testButton)
        statusPad.addView(liveTestButton)
        statusCard.addView(statusPad)
        outer.addView(statusCard, cardLayoutParams())

        // Section: WHEN SOMEONE LOOKS
        outer.addView(createSectionHeader("WHEN SOMEONE LOOKS"))
        val reactionCard = createCard()
        reactionValueView = TextView(this)
        reactionCard.addView(
            createSettingRow("Action on peep", reactionValueView) { showReactionPicker() }
        )
        reactionCard.addView(createDivider())
        strengthValueView = TextView(this)
        reactionCard.addView(
            createSettingRow("Privacy Display strength", strengthValueView) { showStrengthPicker() }
        )
        outer.addView(reactionCard, cardLayoutParams())

        // Section: WHEN TO MONITOR
        outer.addView(createSectionHeader("WHEN TO MONITOR"))
        val scopeCard = createCard()
        triggerValueView = TextView(this)
        scopeCard.addView(
            createSettingRow("Trigger condition", triggerValueView) { showTriggerPicker() }
        )
        scopeCard.addView(createDivider())
        selectedAppsValueView = TextView(this)
        selectedAppsRow = createSettingRow("Selected sensitive apps", selectedAppsValueView) {
            startActivity(Intent(this, AppPickerActivity::class.java))
        }
        scopeCard.addView(selectedAppsRow)
        outer.addView(scopeCard, cardLayoutParams())

        // Section: AI & BATTERY
        outer.addView(createSectionHeader("AI & BATTERY"))
        val aiCard = createCard()
        aiSensitivityValueView = TextView(this)
        aiCard.addView(
            createSettingRow("AI gaze intelligence", aiSensitivityValueView) { showAiSensitivityPicker() }
        )
        aiCard.addView(createDivider())
        scanProfileValueView = TextView(this)
        aiCard.addView(
            createSettingRow("Power scan profile", scanProfileValueView) { showScanProfilePicker() }
        )
        aiCard.addView(createDivider())
        skipCameraChipSwitch = Switch(this)
        aiCard.addView(
            createSwitchRow(
                "Skip camera chip animation",
                "Uses only the green dot so the status bar & Dynamic Island don't glitch when camera starts",
                skipCameraChipSwitch
            ) { checked ->
                prefs.skipCameraChipAnim = checked
                if (LiveServiceState.serviceRunning) {
                    if (checked) {
                        SamsungPrivacyController.applyPrivacyChipSuppression(this, prefs)
                    } else {
                        SamsungPrivacyController.restorePrivacyChipIfOwned(prefs)
                    }
                }
            }
        )
        outer.addView(aiCard, cardLayoutParams())

        // Section: TIMING & SYSTEM
        outer.addView(createSectionHeader("TIMING & SYSTEM"))
        val tuningCard = createCard()
        debounceValueView = TextView(this)
        tuningCard.addView(
            createSettingRow("Confirmation delay", debounceValueView) { showDebouncePicker() }
        )
        tuningCard.addView(createDivider())
        cooldownValueView = TextView(this)
        tuningCard.addView(
            createSettingRow("Auto-off delay after eyes leave", cooldownValueView) { showCooldownPicker() }
        )
        tuningCard.addView(createDivider())

        vibrateSwitch = Switch(this)
        tuningCard.addView(
            createSwitchRow(
                "Haptic alert on peep",
                "Subtle double tap when someone looks",
                vibrateSwitch
            ) { checked ->
                prefs.vibrateOnPeep = checked
            }
        )
        tuningCard.addView(createDivider())

        bootSwitch = Switch(this)
        tuningCard.addView(
            createSwitchRow(
                "Start on boot",
                "Restore gaze monitoring after restart",
                bootSwitch
            ) { checked ->
                prefs.startOnBoot = checked
            }
        )
        outer.addView(tuningCard, cardLayoutParams())

        rootScroll = ScrollView(this).apply {
            setBackgroundColor(getColor(R.color.window_bg))
            addView(outer)
        }
        setContentView(rootScroll)
    }

    private fun refreshAll() {
        refreshBanners()
        refreshMasterRow()
        refreshStatusCard()
        reactionValueView.text = prefs.reactionMode.label
        strengthValueView.text = prefs.privacyStrength.label
        triggerValueView.text = prefs.triggerMode.label

        val count = prefs.selectedPackages.size
        selectedAppsValueView.text = when {
            count == 0 -> "None selected"
            count == 1 -> "1 app selected"
            else -> "$count apps selected"
        }
        selectedAppsRow.alpha = if (prefs.triggerMode == TriggerMode.SELECTED_APPS) 1.0f else 0.65f

        aiSensitivityValueView.text = prefs.aiSensitivity.label
        scanProfileValueView.text = prefs.scanProfile.label
        skipCameraChipSwitch.isChecked = prefs.skipCameraChipAnim
        debounceValueView.text = formatMs(prefs.debounceMs, zeroLabel = "0 ms (Instant)")
        cooldownValueView.text = formatMs(prefs.cooldownMs, zeroLabel = "2 s")
        vibrateSwitch.isChecked = prefs.vibrateOnPeep
        bootSwitch.isChecked = prefs.startOnBoot
    }

    private fun refreshMasterRow() {
        if (masterSwitch.isChecked != prefs.enabled) {
            masterSwitch.isChecked = prefs.enabled
        }
        masterSubtitle.text = if (prefs.enabled) {
            "${prefs.triggerMode.label} • ${prefs.reactionMode.label}"
        } else {
            "Off • Tap or use Quick Settings tile"
        }
    }

    private fun refreshStatusCard() {
        val activeColor = when {
            LiveServiceState.peepActive -> getColor(R.color.status_alert)
            LiveServiceState.cameraState == GazeCameraMonitor.CameraState.ACTIVE -> getColor(R.color.status_active)
            LiveServiceState.serviceRunning -> getColor(R.color.accent)
            else -> getColor(R.color.status_idle)
        }
        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(activeColor)
        }

        statusTitle.text = if (LiveServiceState.serviceRunning) {
            LiveServiceState.statusText
        } else {
            "Monitor stopped"
        }

        val hardwarePrivacy = SamsungPrivacyController.isPrivacyDisplayActive(this)
        val hardwareLevel = if (SamsungPrivacyController.getPrivacyLevel(this) == 1) "Maximum" else "Standard"
        val fgPkg = LiveServiceState.foregroundApp
        val fgText = if (!fgPkg.isNullOrBlank()) foregroundMonitor.getAppLabel(fgPkg) else "None"

        statusDetail.text =
            "Samsung Privacy Display: ${if (hardwarePrivacy) "ON ($hardwareLevel)" else "OFF"}\n" +
                "Live Alert promotion: ${if (GazeNotificationManager.canPostPromoted(this)) "Allowed" else "Not granted"} • Foreground: $fgText"
    }

    private fun refreshBanners() {
        bannerContainer.removeAllViews()

        if (!hasPermission(Manifest.permission.CAMERA)) {
            addWarningBanner(
                "Camera permission needed",
                "Front-camera face detection requires Camera permission. Frames never leave memory.",
                "Grant Camera"
            ) {
                requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
            }
        }

        if (Build.VERSION.SDK_INT >= 33 && !hasPermission(Manifest.permission.POST_NOTIFICATIONS)) {
            addWarningBanner(
                "Notification permission needed",
                "Required to show the Live Alert pill and foreground monitor notice.",
                "Grant Notifications"
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            }
        }

        if (rootAvailable == false) {
            addWarningBanner(
                "Root access required for Hardware Privacy",
                "Grant root to Gaze Privacy in KernelSU Manager to toggle Samsung Hardware Privacy Display. Live Alert only works without root.",
                "Recheck Root"
            ) {
                recheckRootAsync(showToast = true)
            }
        }

        if (!foregroundMonitor.hasUsageStatsPermission()) {
            val priority = if (prefs.triggerMode == TriggerMode.SELECTED_APPS) {
                "Required for Selected sensitive apps mode and auto-pausing in Camera."
            } else {
                "Recommended so Gaze Privacy can pause cleanly before you open Camera."
            }
            addWarningBanner(
                "Usage access not granted",
                priority,
                "Grant Usage Access"
            ) {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            }
        }

        if (Build.VERSION.SDK_INT >= 36 && !GazeNotificationManager.canPostPromoted(this)) {
            addWarningBanner(
                "Live Notification chip restricted",
                "Allow Live Notifications for Gaze Privacy so peep alerts appear in the status bar pill & Now Bar.",
                "Allow Live Alerts"
            ) {
                try {
                    startActivity(
                        Intent("android.settings.MANAGE_APP_POST_PROMOTED_NOTIFICATIONS").apply {
                            data = Uri.parse("package:$packageName")
                        }
                    )
                } catch (_: Throwable) {
                    startActivity(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                        }
                    )
                }
            }
        }

        if (SamsungPrivacyController.isQuickStarHidingChips(this)) {
            addWarningBanner(
                "Good Lock QuickStar is hiding status chips",
                "QuickStar currently sets ongoing indicator chips hidden, which suppresses the status-bar peep pill.",
                "Enable Status Chip (Root)"
            ) {
                Thread {
                    val ok = SamsungPrivacyController.enableQuickStarOngoingChipRoot()
                    mainHandler.post {
                        Toast.makeText(
                            this,
                            if (ok) "Status bar ongoing chips enabled" else "Could not update QuickStar setting",
                            Toast.LENGTH_SHORT
                        ).show()
                        refreshBanners()
                    }
                }.start()
            }
        }
    }

    private fun addWarningBanner(title: String, message: String, actionLabel: String, onClick: () -> Unit) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_banner_warn)
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }
        val titleTv = TextView(this).apply {
            text = title
            setTextColor(getColor(R.color.warn_text))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val msgTv = TextView(this).apply {
            text = message
            setTextColor(getColor(R.color.warn_text))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, dp(10))
        }
        val btn = TextView(this).apply {
            text = actionLabel
            setTextColor(getColor(R.color.accent_text))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setBackgroundResource(R.drawable.bg_btn_primary)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
        }
        card.addView(titleTv)
        card.addView(msgTv)
        card.addView(btn)
        bannerContainer.addView(card, cardLayoutParams())
    }

    private fun openCameraTest() {
        if (!hasPermission(Manifest.permission.CAMERA)) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA_TEST)
            return
        }
        startActivity(Intent(this, CameraTestActivity::class.java))
    }

    private fun runPeepTest() {
        localTestRunnable?.let { mainHandler.removeCallbacks(it) }
        Toast.makeText(
            this,
            "Minimizing to show Dynamic Island & Privacy Display (5s)...",
            Toast.LENGTH_SHORT
        ).show()

        // One UI hides an app's Live Notification pill while that app is in the foreground.
        moveTaskToBack(true)
        mainHandler.postDelayed({
            if (LiveServiceState.serviceRunning) {
                GazeMonitorService.start(this, GazeMonitorService.ACTION_SIMULATE_PEEP)
                return@postDelayed
            }

            if (prefs.vibrateOnPeep) {
                try {
                    getSystemService(VibratorManager::class.java)?.defaultVibrator
                        ?.vibrate(VibrationEffect.createWaveform(longArrayOf(0L, 55L, 65L, 85L), -1))
                } catch (_: Throwable) {
                }
            }

            val mode = prefs.reactionMode
            val enablePrivacy = mode == ReactionMode.PRIVACY_AND_ALERT || mode == ReactionMode.PRIVACY_ONLY
            val showAlert = mode == ReactionMode.PRIVACY_AND_ALERT || mode == ReactionMode.ALERT_ONLY
            if (enablePrivacy) {
                SamsungPrivacyController.enableHardwarePrivacy(this, prefs.privacyStrength, prefs) {
                    refreshStatusCard()
                }
            }
            if (showAlert) {
                GazeNotificationManager.showPeepAlert(
                    context = this,
                    faceCount = 2,
                    privacyDisplayEnabled = enablePrivacy,
                    isTest = true,
                    confidencePercent = 94
                )
            }
            refreshStatusCard()

            val revert = Runnable {
                SamsungPrivacyController.disableHardwarePrivacyIfOwned(this, prefs) {
                    refreshStatusCard()
                }
                GazeNotificationManager.cancelPeepAlert(this)
                refreshStatusCard()
            }
            localTestRunnable = revert
            mainHandler.postDelayed(revert, 5000L)
        }, 350L)
    }

    private fun showReactionPicker() {
        val modes = ReactionMode.entries
        val labels = modes.map { "${it.label}\n${it.description}" }.toTypedArray()
        val current = modes.indexOf(prefs.reactionMode).coerceAtLeast(0)
        AlertDialog.Builder(this, dialogTheme())
            .setTitle("Action on peep")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                prefs.reactionMode = modes[which]
                if (LiveServiceState.serviceRunning) {
                    GazeMonitorService.start(this, GazeMonitorService.ACTION_REFRESH_POLICY)
                }
                refreshAll()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showStrengthPicker() {
        val items = PrivacyStrength.entries
        val labels = items.map { it.label }.toTypedArray()
        val current = items.indexOf(prefs.privacyStrength).coerceAtLeast(0)
        AlertDialog.Builder(this, dialogTheme())
            .setTitle("Privacy Display strength")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                prefs.privacyStrength = items[which]
                refreshAll()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAiSensitivityPicker() {
        val modes = AiSensitivity.entries
        val labels = modes.map { "${it.label}\n${it.description}" }.toTypedArray()
        val current = modes.indexOf(prefs.aiSensitivity).coerceAtLeast(0)
        AlertDialog.Builder(this, dialogTheme())
            .setTitle("AI gaze intelligence")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                prefs.aiSensitivity = modes[which]
                if (LiveServiceState.serviceRunning) {
                    GazeMonitorService.start(this, GazeMonitorService.ACTION_REFRESH_POLICY)
                }
                refreshAll()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showScanProfilePicker() {
        val profiles = ScanProfile.entries
        val labels = profiles.map { it.label }.toTypedArray()
        val current = profiles.indexOf(prefs.scanProfile).coerceAtLeast(0)
        AlertDialog.Builder(this, dialogTheme())
            .setTitle("Power scan profile")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                prefs.scanProfile = profiles[which]
                if (LiveServiceState.serviceRunning) {
                    GazeMonitorService.start(this, GazeMonitorService.ACTION_REFRESH_POLICY)
                }
                refreshAll()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showTriggerPicker() {
        val modes = TriggerMode.entries
        val labels = modes.map { "${it.label}\n${it.description}" }.toTypedArray()
        val current = modes.indexOf(prefs.triggerMode).coerceAtLeast(0)
        AlertDialog.Builder(this, dialogTheme())
            .setTitle("When to monitor")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                val picked = modes[which]
                prefs.triggerMode = picked
                if (LiveServiceState.serviceRunning) {
                    GazeMonitorService.start(this, GazeMonitorService.ACTION_REFRESH_POLICY)
                }
                refreshAll()
                dialog.dismiss()
                if (picked == TriggerMode.SELECTED_APPS && prefs.selectedPackages.isEmpty()) {
                    startActivity(Intent(this, AppPickerActivity::class.java))
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showDebouncePicker() {
        val options = longArrayOf(0L, 300L, 600L, 1000L, 1500L)
        val labels = options.map { formatMs(it, zeroLabel = "0 ms (Instant)") }.toTypedArray()
        val current = options.indexOfFirst { it == prefs.debounceMs }.coerceAtLeast(1)
        AlertDialog.Builder(this, dialogTheme())
            .setTitle("Confirmation delay")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                prefs.debounceMs = options[which]
                refreshAll()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showCooldownPicker() {
        val options = longArrayOf(2000L, 4000L, 6000L, 10000L, 15000L)
        val labels = options.map { formatMs(it, zeroLabel = "2 s") }.toTypedArray()
        val current = options.indexOfFirst { it == prefs.cooldownMs }.coerceAtLeast(1)
        AlertDialog.Builder(this, dialogTheme())
            .setTitle("Auto-off delay after eyes leave")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                prefs.cooldownMs = options[which]
                refreshAll()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun recheckRootAsync(showToast: Boolean) {
        Thread {
            val ok = SamsungPrivacyController.checkRootAccess()
            mainHandler.post {
                val changed = rootAvailable != ok
                rootAvailable = ok
                if (changed) {
                    refreshBanners()
                }
                if (showToast) {
                    Toast.makeText(
                        this,
                        if (ok) "Root access verified" else "Root access not granted",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }.start()
    }

    private fun dialogTheme(): Int {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return if (night) {
            android.R.style.Theme_DeviceDefault_Dialog_Alert
        } else {
            android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
        }
    }

    private fun createSectionHeader(text: String): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(getColor(R.color.accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.06f
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }

    private fun createCard(): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
        }

    private fun createSettingRow(
        title: String,
        valueView: TextView,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(15), dp(20), dp(15))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val titleTv = TextView(this).apply {
            text = title
            setTextColor(getColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        }
        valueView.apply {
            setTextColor(getColor(R.color.accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        }
        row.addView(titleTv)
        row.addView(valueView)
        return row
    }

    private fun createSwitchRow(
        title: String,
        subtitle: String,
        switchView: Switch,
        onToggle: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(18), dp(14))
            isClickable = true
            isFocusable = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
        }
        col.addView(
            TextView(this).apply {
                text = title
                setTextColor(getColor(R.color.text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            }
        )
        col.addView(
            TextView(this).apply {
                text = subtitle
                setTextColor(getColor(R.color.text_secondary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, dp(2), 0, 0)
            }
        )
        styleSwitch(switchView)
        switchView.setOnCheckedChangeListener { _, checked -> onToggle(checked) }
        row.setOnClickListener { switchView.toggle() }
        row.addView(col)
        row.addView(switchView)
        return row
    }

    private fun styleSwitch(sw: Switch) {
        val states = arrayOf(
            intArrayOf(android.R.attr.state_checked),
            intArrayOf()
        )
        sw.thumbTintList = ColorStateList(
            states,
            intArrayOf(Color.WHITE, 0xFFE5E7EB.toInt())
        )
        sw.trackTintList = ColorStateList(
            states,
            intArrayOf(getColor(R.color.accent), 0xFF52525B.toInt())
        )
    }

    private fun createDivider(): View =
        View(this).apply {
            setBackgroundColor(getColor(R.color.divider))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                marginStart = dp(20)
                marginEnd = dp(20)
            }
        }

    private fun cardLayoutParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(12)
        }

    private fun hasPermission(permission: String): Boolean =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun formatMs(ms: Long, zeroLabel: String): String = when {
        ms <= 0L -> zeroLabel
        ms < 1000L -> "$ms ms"
        ms % 1000L == 0L -> "${ms / 1000L} s"
        else -> "${ms / 1000.0} s"
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()

    companion object {
        private const val REQ_CAMERA = 101
        private const val REQ_NOTIF = 102
        private const val REQ_CAMERA_TEST = 103
    }
}
