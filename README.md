<p align="center">
  <img src="docs/images/banner.png" width="100%" alt="One UI Gaze Privacy" />
</p>

<p align="center">
  <strong>3D gaze peep protection for Samsung's Hardware Privacy Display</strong><br />
  <sub>One UI 9.5 / Android 17 &middot; Galaxy S26 Ultra (<code>SM-S948U1</code>) &middot; Kotlin &middot; MediaPipe 3D &middot; KernelSU / Magisk</sub><br /><br />
  <a href="https://github.com/Sunehildeep/oneui-gaze-privacy/releases/latest"><strong>Download APK (v1.0.1)</strong></a>
</p>

---

Stock Samsung Privacy Display can be toggled manually or tied to specific apps, but it has no built-in shoulder-surfing detection. **One UI Gaze Privacy** runs lightweight front-camera detection in the background, turns Hardware Privacy Display on the moment someone else looks at your screen, and turns it back off once they look away or leave.

## How it works

<p align="center">
  <img src="docs/images/gaze-3d-concept.png" width="100%" alt="3D Gaze Detection Concept" />
</p>

Detection runs completely offline in two stages so normal solo use doesn't keep ML active:

1. **ISP Face Gate (`Camera2 STATISTICS_FACES`):** While 0 or 1 face is in front of the phone, detection stays on Qualcomm's hardware ISP face counter and skips MediaPipe inference (`0%` ML CPU/GPU usage).
2. **3D Gaze Ray (`MediaPipe Face Landmarker`):** Once 2+ faces enter frame, `face_landmarker.task` runs locally. The closest centered face by 3D distance is treated as the owner, and each additional face is scored using:
   - **4x4 3D facial transformation matrix** — physical distance (`cm`) and 3D head yaw, pitch, and roll.
   - **Eye-look blendshapes + iris landmarks (`#468` / `#473`)** — horizontal and vertical eye deflection plus blink openness.
   - **Screen-plane ray intersection** — casts a 3D ray from the onlooker's eyes onto the phone's `Z = 0` plane so passersby, people looking away, closed eyes, or faces beyond your distance limit are ignored.

<p align="center">
  <img src="docs/images/pipeline.png" width="100%" alt="Detection Pipeline" />
</p>

## Highlights

- **Native One UI Privacy Display control:** Acquires and releases One UI's native `gaze_privacy` display token (`cmd window pd token acquire/release`) instead of fighting Samsung's manual or custom rules.
- **Respects your current state:** Skips acquiring a token or altering `privacy_display_level` if Samsung Privacy Display is already enabled externally, so your manual/rule-based toggle stays untouched when the onlooker leaves.
- **One UI Live Notification pill:** Shows an ongoing Now Bar / status-bar alert (`Someone is peeking`) with quick **Keep On** (hands off to manual Privacy Display) and **Dismiss** actions.
- **No status-bar flicker on camera wake:** Temporarily suppresses Samsung's expanding green camera-chip animation (`quickstar_indicator_hide_privacy_chip = 0`, keeping the persistent green privacy dot) while monitoring is active, and restores your original QuickStar setting when stopped.
- **Live 3D Camera Test:** Real-time overlay showing face boxes, iris dots, distance in `cm`, live gaze ray vectors, and a **Simulated 2nd Person** toggle (`Looking at screen` vs `Looking away`) so you can test triggers on your own.
- **Context-aware pausing:** Automatically suspends camera monitoring when the screen turns off, on the lock screen, inside unsupported foreground apps (in Selected Apps mode), or whenever you open a Camera app.

## App Interface & Settings

<p align="center">
  <img src="docs/images/app-ui.png" width="300" alt="One UI Gaze Privacy settings interface" />
</p>

### Detection sensitivity

| Preset | Max 3D distance | Gaze score threshold | Behavior |
| --- | --- | --- | --- |
| **Strict AI** | `125 cm` | `0.62` | Requires close proximity, eyes open, and direct gaze at the screen |
| **Balanced AI** *(default)* | `175 cm` | `0.46` | Tolerates slight angles while ignoring distant passersby and people looking away |
| **Sensitive AI** | `240 cm` | `0.32` | Triggers faster on nearby faces angled toward the screen |
| **Hardware ISP only** | No cutoff | Any 2+ faces | Zero ML; triggers immediately whenever Camera2 ISP sees 2+ faces |

### Scan profiles & timing

| Setting | Options |
| --- | --- |
| **Scan profile** | `Instant (Continuous)` &middot; `Balanced (Check every 2.5s)` &middot; `Battery Saver (Check every 5s)` |
| **Confirmation delay** | Default `300 ms` before triggering Privacy Display |
| **Auto-off delay** | Default `4s` (`4000 ms`) cooldown after the onlooker leaves or looks away |
| **Trigger condition** | `Always on while unlocked` &middot; `Selected sensitive apps` &middot; `When Samsung Privacy is active` |

## Requirements

| Reaction mode | Root needed? | What it does |
| --- | --- | --- |
| **Hardware Privacy + Live Alert** *(default)* | Yes (KernelSU / Magisk) | Enables Samsung Hardware Privacy Display via `cmd window pd` and posts the Live Alert pill |
| **Hardware Privacy only** | Yes (KernelSU / Magisk) | Silently toggles Samsung Hardware Privacy Display without a peep alert notification |
| **Live Alert only** | No | Shows the Now Bar / status pill and vibrates without toggling Hardware Privacy Display |

- **Device:** Samsung device with Hardware Privacy Display on One UI 9.5 (Android 17, `arm64-v8a`).
- **Root features:** **Skip camera chip animation** (`quickstar_indicator_hide_privacy_chip`) and the one-tap QuickStar ongoing-chip restore also require root, in addition to Hardware Privacy Display control.
- **Permissions:** Camera, Notifications, and Usage Access (only needed when using `Selected sensitive apps` trigger mode).

## Download

Grab the prebuilt `GazePrivacy-v1.0.1.apk` directly from the [Releases](https://github.com/Sunehildeep/oneui-gaze-privacy/releases/latest) page and install it on the device or over ADB:

```bash
adb install -r GazePrivacy-v1.0.1.apk
```

## Building

Requires **JDK 21** and **Android SDK 37** (`buildToolsVersion 36.0.0`). The MediaPipe `face_landmarker.task` model is already bundled in `app/src/main/assets/`.

```bash
git clone https://github.com/Sunehildeep/oneui-gaze-privacy.git
cd oneui-gaze-privacy
./gradlew :app:assembleDebug
```

Install the debug APK over ADB:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Notes

- **Testing the Live Alert pill:** One UI hides an app's own promoted Live Notification pill while that app is open in the foreground, so tapping **Test Peep Alert (5s)** moves the app to the background for 5 seconds so you can preview the status-bar pill.
- **QuickStar ongoing chip banner:** If you previously hid ongoing status-bar chips in Good Lock / QuickStar (`quickstar_indicator_hide_ongoing_chip = 0`), the app displays a banner with a one-tap toggle to restore them.
- **Quick Settings tile:** Includes a **Gaze Privacy** Quick Settings tile for starting and stopping monitoring without opening the app.

## License

MIT — see [LICENSE](LICENSE).
