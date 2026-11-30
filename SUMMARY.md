# Laser Detect – project summary

Android app that detects a short red laser pulse on a target and marks the hit
position on screen. The phone sits in a holder and doesn't move. Long-term goal:
general "pattern detection"; laser dot is step 1.

## Hardware / constraints
- Phone: **Poco X7 Pro** (Dimensity 8400, main cam Sony LYT-600 50 MP, HyperOS).
- Camera2 checked with a probe app: **hardware level LEVEL_3, MANUAL_SENSOR available**.
- Laser: **red**. Pulse length unknown. Could measure it with the stock slow-mo camera
  (count frames) or check it with the "Laser Academy" app. Assume a 30 fps camera is enough.
- Target surface can change. Only the **position** is needed (no timing).

## Build / tooling
- Plain Kotlin + Camera2 + framework views. **No AndroidX or other libraries.**
- AGP 9.2.1 (built-in Kotlin), Gradle 9.4.1 wrapper, compileSdk 37, targetSdk 36, minSdk 30.
- `settings.gradle.kts` maps the plugin id `com.android.application` to
  `com.android.tools.build:gradle` (the plugin marker wasn't cached).
- Build: `./gradlew assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`
- adb: `~/Android/Sdk/platform-tools/adb` (not on PATH). The phone has not been connected over
  USB yet; the APK was installed manually. On HyperOS, USB install needs "Install via USB".
- User rule: don't install or change anything outside the project folder without asking.
  (The user allowed Gradle to download dependencies into `~/.gradle` once.)

## Code (app/src/main/java/com/patterndetect/)
- **LaserDetector.kt** – the algorithm, run on YUV_420_888 frames:
  - Background model of Y and of V (Cr) as float arrays. Normal pixels learn with
    alpha 0.03; candidate pixels learn with alphaSlow 0.004. Warmup is 10 frames after a reset.
  - A pixel is a candidate when Y − bgY > `diffThreshold` (default 40).
  - If more than 2% of pixels are candidates, it treats it as a global change: it relearns the
    background and reports no hit.
  - Candidates are grouped into 8-connected blobs (flood fill).
    `minArea = 1`, `maxArea = max(50, w*h/1500)`.
  - Red check: max Cr rise in the blob's bounding box ±3 px must be ≥ `redThreshold`
    (default 6), when `requireRed` is on. This handles a saturated white core with a red ring.
  - Result: the brightness-weighted centroid of the strongest blob, normalized to 0..1.
- **CameraController.kt** – Camera2:
  - Picks the first back camera. Analysis size is the largest 16:9 YUV size ≤ 1280 wide
    (1280×720). Preview is a SurfaceView at a 16:9 size ≤ 1920 wide.
  - SETUP mode: AE/AF (continuous video)/AWB all auto, for aiming. No detection.
  - DETECT mode: AE off, manual exposure, ISO and frame duration, AF off with the focus
    distance kept from the last SETUP result, AWB DAYLIGHT, noise reduction, edge enhancement,
    OIS and video stabilization off.
  - `CONTROL_ZOOM_RATIO` is always set (zoom feature).
  - ImageReader uses `acquireNextImage` (never drops frames). Analysis runs on its own
    HandlerThread.
- **MainActivity.kt** – locked to landscape. Preview on the left, buttons on the right:
  Mode (SETUP/DETECT), Exp ±, ISO ±, Zoom ± (plus pinch on the preview), Thr ±,
  30/60 fps, Red on/off, Recalib, Clear.
  - Hits stay on screen as numbered markers (newest in yellow) with a beep. Shot merging: any detection within
    500 ms of the previous detecting frame counts as the same shot, wherever it is (the window
    restarts on each detecting frame). The 4% distance check was removed because a laser that
    moved during the pulse left 2 dots.
  - Zoom rescales existing markers around the center.
  - Settings saved in SharedPreferences ("settings"): exposureNs, iso, fps, zoom, threshold,
    requireRed. Defaults: 20 ms, ISO 100, 30 fps, 1×, thr 40, red on.
  - Status text: mode, fps, exp, ISO, zoom, thr, maxΔ (frame-wide max Y rise), candidates,
    processing ms, and a persistent "last hit: area, peak, red, Δ+ over thr" line.
- **OverlayView.kt** – draws markers and status. `AspectFrame` keeps the preview at 16:9.

## What worked (user tested)
- The red dot is detected correctly and markers land in the right place, so no rotation fix
  is needed.
- Noise without the laser: maxΔ ≈ 7, threshold 40.
- One hit: **area 79, peak 63, red 95**. ("Δ+210" was misleading: it used the frame-wide
  maxΔ, not the dot's own rise.)
  - Takeaway: **red (Cr) is the strong signal; brightness (Y) is the weak one.** Pure red
    gives low luma (max ≈ 76), so the brightness margin over thr 40 is small.

## Current state (after a revert)
- The code is back to the **zoom version** (buttons + pinch, zoom key always set). The user
  said that version worked.
- Two later builds were reverted:
  1. Showing the dot's own `rise` in the "last hit" line.
  2. A diagnostics fix: a `camera:` line showing the exposure, ISO, AE mode and zoom the
     camera really used (from CaptureResult), with an "!! NOT APPLIED" warning; zoom key sent
     only when zoom ≠ 1×; minArea raised to 3+.
- The reverted APK is built but **not tested yet**.

## Resolved: false hits in DETECT (2026-11-30)
- Cause: the red check was too weak (`redThreshold` 6) and single pixels counted
  (`minArea` 1), so chroma noise passed as hits.
- Fix: `redThreshold` 25, `minArea` 3. Also added a `camera:` line (the real exposure, ISO,
  AE mode and zoom from CaptureResult, with "!! NOT APPLIED") and a "last hit" line showing the
  blob's area, rise and red against their thresholds.
- User tested: **works at zoom 1× and 2×, no false hits.** Hit at 2×, ISO 400, exp 12 ms:
  area 329, peak 255, rise 184, red 92. That's a wide margin over the thresholds
  (rise 40, red 25, area 3).

## Ideas / next steps
- Make **redness (Cr rise) the main detection signal** and brightness the confirmation.
- Raise minArea to reject single-pixel noise (real dot ≈ 80 px).
- Show the dot's own rise and red values against their thresholds.
- Optional 650 nm bandpass filter over the lens.
- Later: 4-corner target calibration (perspective mapping), hit list export.
- Connect the phone via USB so builds can be installed and logcat read directly.
