# One UI Gaze Privacy

Automatic peep detection for Samsung's hardware Privacy Display on One UI 9.5.

Stock Samsung Privacy Display can be toggled manually or per-app, but it has no built-in shoulder-surfing detection. This app adds front-camera gaze detection on top of it: it runs in the background, turns hardware Privacy Display on when another person looks at your screen, and turns it back off once they look away or leave.

Built and tested on a Galaxy S26 Ultra (`SM-S948U1`, One UI 9.5 / Android 17, KernelSU).

## What it does

- Watches for extra faces using the front camera and checks whether they're actually looking at the screen instead of just passing by.
- Automatically turns Samsung Hardware Privacy Display on using One UI's native `gaze_privacy` display token (`cmd window pd token acquire/release`), then releases it after a configurable cooldown once the peeper looks away.
- Skips toggling Privacy Display if you already have it turned on manually or through Samsung's own rules, so it won't interfere with your setting or turn it off afterward.
- Shows a One UI Live Notification / Now Bar alert (`Someone is peeking`) with quick `Keep On` and `Dismiss` actions.
- Suppresses Samsung's expanding green camera chip animation while monitoring is active (keeping just the green dot) so it doesn't hide the status bar and break the Live Notification pill. Restores the original QuickStar value when stopped.
- Includes a live camera test screen with face boxes, iris markers, 3D distance (`cm`) / gaze ray overlay, and a simulated second person toggle to test detection without needing someone next to you.
- Pauses automatically when the screen turns off, on the lock screen, or whenever you open the Camera app.

## How detection works

Detection runs completely offline in two stages to keep battery usage low:

1. **Hardware face gate (Camera2 ISP):** While only 0 or 1 face is in frame, the app relies on the ISP's hardware face metadata (`STATISTICS_FACES`) and skips running ML inference.
2. **On-device 3D gaze check (MediaPipe Face Landmarker):** Once 2+ faces appear, frames are passed to the bundled `face_landmarker.task` model. The closest centered face (by 3D distance) is treated as the owner, and each additional face is evaluated using MediaPipe's 4x4 3D facial transformation matrix (distance in cm and head yaw/pitch/roll) combined with eye-look blendshapes and iris landmarks to cast a 3D gaze ray onto the phone screen plane. People looking away, closing their eyes, or too far in the background are ignored.

You can switch between `Strict`, `Balanced`, `Sensitive`, and `Hardware ISP only`, and choose `Continuous`, `Balanced` (2.5s), or `Battery Saver` (5s) scan intervals.

## Requirements

- Samsung device with Hardware Privacy Display on One UI 9.5 (Android 17, `arm64-v8a`).
- **Root (KernelSU / Magisk)** for toggling Hardware Privacy Display (`cmd window pd`) and suppressing the status-bar camera chip animation.
  - Without root, the app still works in **Live Alert only** mode (Now Bar / notification + vibration, no automatic hardware toggle).
- Permissions: Camera, Notifications, and Usage Access (only needed if you use "Selected sensitive apps" mode).

## Building

Requires JDK 21 and Android SDK 37 (`buildToolsVersion 36.0.0`).

```bash
git clone https://github.com/Sunehildeep/oneui-gaze-privacy.git
cd oneui-gaze-privacy
./gradlew :app:assembleDebug
```

Install the APK:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The MediaPipe `face_landmarker.task` model is already bundled under `app/src/main/assets/`, so no extra downloads are required.

## Notes

- One UI hides an app's own Live Notification pill while that app is open in the foreground, so the in-app "Test Live Alert" button sends the app to the background for 5 seconds so you can see the pill in the status bar.
- If you previously hid ongoing status bar chips with Good Lock / QuickStar (`quickstar_indicator_hide_ongoing_chip`), the app will show a banner with a one-tap fix to re-enable them.
- Quick Settings tile (`Gaze Privacy`) is included for toggling monitoring on/off without opening the app.
