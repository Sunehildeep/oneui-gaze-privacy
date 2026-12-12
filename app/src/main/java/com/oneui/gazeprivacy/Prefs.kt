package com.oneui.gazeprivacy

import android.content.Context
import android.content.SharedPreferences

enum class ReactionMode(val id: String, val label: String, val description: String) {
    PRIVACY_AND_ALERT(
        "privacy_and_alert",
        "Hardware Privacy + Live Alert",
        "Auto-enables Samsung Privacy Display and shows a Now Bar / status pill"
    ),
    PRIVACY_ONLY(
        "privacy_only",
        "Hardware Privacy only",
        "Silently enables Samsung Privacy Display without alert notification"
    ),
    ALERT_ONLY(
        "alert_only",
        "Live Alert only",
        "Shows a Now Bar / status pill without toggling full-screen Privacy Display"
    );

    companion object {
        fun fromId(id: String?): ReactionMode =
            entries.firstOrNull { it.id == id } ?: PRIVACY_AND_ALERT
    }
}

enum class TriggerMode(val id: String, val label: String, val description: String) {
    SELECTED_APPS(
        "selected_apps",
        "Selected sensitive apps",
        "Monitors only while one of your chosen apps is open"
    ),
    SAMSUNG_PRIVACY_ACTIVE(
        "samsung_privacy_active",
        "When Samsung Privacy is active",
        "Monitors whenever One UI Privacy Display is active (full or partial)"
    ),
    ALWAYS_ON(
        "always_on",
        "Always on while unlocked",
        "Monitors whenever screen is unlocked (pauses automatically for Camera)"
    );

    companion object {
        fun fromId(id: String?): TriggerMode =
            entries.firstOrNull { it.id == id } ?: ALWAYS_ON
    }
}

enum class PrivacyStrength(val id: String, val levelValue: Int, val label: String) {
    FOLLOW_SAMSUNG("follow", -1, "Follow Samsung"),
    STANDARD("standard", 0, "Standard"),
    MAXIMUM("maximum", 1, "Maximum");

    companion object {
        fun fromId(id: String?): PrivacyStrength =
            entries.firstOrNull { it.id == id } ?: FOLLOW_SAMSUNG
    }
}

enum class AiSensitivity(
    val id: String,
    val label: String,
    val description: String,
    val minFaceWidth: Float,
    val maxDistanceCm: Float,
    val peepThreshold: Float
) {
    STRICT(
        "strict",
        "Strict AI — Direct screen gaze",
        "Requires close proximity, eyes open, and direct gaze at screen",
        0.105f,
        125f,
        0.62f
    ),
    BALANCED(
        "balanced",
        "Balanced AI — Recommended",
        "Ignores distant passersby and people looking away",
        0.075f,
        175f,
        0.46f
    ),
    SENSITIVE(
        "sensitive",
        "Sensitive AI — Wide angle",
        "Triggers easily on nearby faces angled toward screen",
        0.055f,
        240f,
        0.32f
    ),
    FAST_ISP(
        "fast_isp",
        "Hardware ISP only (No AI)",
        "Triggers on any 2+ faces without eye-gaze filtering",
        0.0f,
        999f,
        0.0f
    );

    companion object {
        fun fromId(id: String?): AiSensitivity =
            entries.firstOrNull { it.id == id } ?: BALANCED
    }
}

enum class ScanProfile(val id: String, val label: String, val intervalMs: Long) {
    BALANCED("balanced", "Balanced — Smart burst every 3s (~1.5%/hr)", 3000L),
    BATTERY_SAVER("battery_saver", "Battery Saver — Check every 6s (<1%/hr)", 6000L),
    CONTINUOUS("continuous", "Instant — Always-on camera (~10%/hr)", 0L);

    companion object {
        fun fromId(id: String?): ScanProfile =
            entries.firstOrNull { it.id == id } ?: BALANCED
    }
}

class Prefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    var reactionMode: ReactionMode
        get() = ReactionMode.fromId(prefs.getString(KEY_REACTION_MODE, ReactionMode.PRIVACY_AND_ALERT.id))
        set(value) = prefs.edit().putString(KEY_REACTION_MODE, value.id).apply()

    var triggerMode: TriggerMode
        get() = TriggerMode.fromId(prefs.getString(KEY_TRIGGER_MODE, TriggerMode.ALWAYS_ON.id))
        set(value) = prefs.edit().putString(KEY_TRIGGER_MODE, value.id).apply()

    var privacyStrength: PrivacyStrength
        get() = PrivacyStrength.fromId(prefs.getString(KEY_PRIVACY_STRENGTH, PrivacyStrength.FOLLOW_SAMSUNG.id))
        set(value) = prefs.edit().putString(KEY_PRIVACY_STRENGTH, value.id).apply()

    var debounceMs: Long
        get() = prefs.getLong(KEY_DEBOUNCE_MS, 300L)
        set(value) = prefs.edit().putLong(KEY_DEBOUNCE_MS, value).apply()

    var cooldownMs: Long
        get() = prefs.getLong(KEY_COOLDOWN_MS, 4000L)
        set(value) = prefs.edit().putLong(KEY_COOLDOWN_MS, value).apply()

    var vibrateOnPeep: Boolean
        get() = prefs.getBoolean(KEY_VIBRATE, true)
        set(value) = prefs.edit().putBoolean(KEY_VIBRATE, value).apply()

    var startOnBoot: Boolean
        get() = prefs.getBoolean(KEY_START_ON_BOOT, true)
        set(value) = prefs.edit().putBoolean(KEY_START_ON_BOOT, value).apply()

    var selectedPackages: Set<String>
        get() = prefs.getStringSet(KEY_SELECTED_PACKAGES, emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet(KEY_SELECTED_PACKAGES, value.toSet()).apply()

    var autoEnabledPrivacy: Boolean
        get() = prefs.getBoolean(KEY_AUTO_PRIVACY_OWNED, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_PRIVACY_OWNED, value).apply()

    var savedPrivacyLevel: Int
        get() = prefs.getInt(KEY_SAVED_PRIVACY_LEVEL, -1)
        set(value) = prefs.edit().putInt(KEY_SAVED_PRIVACY_LEVEL, value).apply()

    var aiSensitivity: AiSensitivity
        get() = AiSensitivity.fromId(prefs.getString(KEY_AI_SENSITIVITY, AiSensitivity.BALANCED.id))
        set(value) = prefs.edit().putString(KEY_AI_SENSITIVITY, value.id).apply()

    var scanProfile: ScanProfile
        get() = ScanProfile.fromId(prefs.getString(KEY_SCAN_PROFILE, ScanProfile.BALANCED.id))
        set(value) = prefs.edit().putString(KEY_SCAN_PROFILE, value.id).apply()

    var skipCameraChipAnim: Boolean
        get() = prefs.getBoolean(KEY_SKIP_CAMERA_CHIP_ANIM, true)
        set(value) = prefs.edit().putBoolean(KEY_SKIP_CAMERA_CHIP_ANIM, value).apply()

    var privacyChipOverridden: Boolean
        get() = prefs.getBoolean(KEY_PRIVACY_CHIP_OVERRIDDEN, false)
        set(value) = prefs.edit().putBoolean(KEY_PRIVACY_CHIP_OVERRIDDEN, value).apply()

    var savedPrivacyChipVal: Int
        get() = prefs.getInt(KEY_SAVED_PRIVACY_CHIP_VAL, -1)
        set(value) = prefs.edit().putInt(KEY_SAVED_PRIVACY_CHIP_VAL, value).apply()

    companion object {
        private const val PREFS_NAME = "gaze_privacy_prefs"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_REACTION_MODE = "reaction_mode"
        private const val KEY_TRIGGER_MODE = "trigger_mode"
        private const val KEY_PRIVACY_STRENGTH = "privacy_strength"
        private const val KEY_DEBOUNCE_MS = "debounce_ms"
        private const val KEY_COOLDOWN_MS = "cooldown_ms"
        private const val KEY_VIBRATE = "vibrate_on_peep"
        private const val KEY_START_ON_BOOT = "start_on_boot"
        private const val KEY_SELECTED_PACKAGES = "selected_packages"
        private const val KEY_AUTO_PRIVACY_OWNED = "auto_enabled_privacy"
        private const val KEY_SAVED_PRIVACY_LEVEL = "saved_privacy_level"
        private const val KEY_AI_SENSITIVITY = "ai_sensitivity"
        private const val KEY_SCAN_PROFILE = "scan_profile"
        private const val KEY_SKIP_CAMERA_CHIP_ANIM = "skip_camera_chip_anim"
        private const val KEY_PRIVACY_CHIP_OVERRIDDEN = "privacy_chip_overridden"
        private const val KEY_SAVED_PRIVACY_CHIP_VAL = "saved_privacy_chip_val"
    }
}
