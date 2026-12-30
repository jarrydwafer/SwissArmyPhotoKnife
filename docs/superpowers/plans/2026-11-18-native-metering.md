# Native Metering Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** In the installed app, meter from Camera2 RAW frames with a linear response, and stream a greyscale preview to the existing page, with browser metering intact on the website.

**Architecture:** A Kotlin Capacitor plugin (`SapkMeter`) runs a RAW + YUV camera session and emits `reading` and `frame` events. Pure Kotlin files hold the Bayer statistics and the geometry. The page gets one metering source interface with browser and native implementations; the maths stays in `Meter`.

**Tech Stack:** Kotlin, Camera2, Capacitor 8, JUnit 4, plain JavaScript in `www/index.html`.

**Spec:** `docs/superpowers/specs/2026-11-18-native-metering-design.md`

## Global Constraints

- Build environment: `export JAVA_HOME=/opt/homebrew/opt/openjdk@21 ANDROID_HOME=$HOME/Library/Android/sdk`.
- Only new dependency: the Kotlin Gradle plugin. Ask before any other.
- No visible redesign. The only visible change is read-only `N` and focal length fields in Setup in the app.
- `t`, `S`, `N` always come from the frame's own capture result.
- Native calibration starts at `k = 1`, `C = 0`, stored apart from the browser's `cfg.k` and `cfg.C`.
- Do not commit: Jarryd has not asked for commits. Leave changes in the working tree.
- Do not tune numbers to make the slope pass. If it misses, stop and report.

## Review Focus

1. Phone rotated while metering: spot cell must still match the screen position (Task 2 test).
2. Lens or format changed mid-stream: readings with the old crop id are not shown (Task 6 phone check).
3. Fully dark or below-black frames: `Y` stays 0 or above and the page does not produce NaN (Task 1 test, Task 6 phone check).
4. App paused or camera taken by another app during metering: reopens on resume, sweep stops cleanly (Task 4 phone check).
5. Camera permission refused or native start fails: falls back to browser metering without a loop (Task 6 phone check).

---

### Task 1: Kotlin build and RAW statistics

**Files:**
- Modify: `android/build.gradle`, `android/app/build.gradle`
- Create: `android/app/src/main/java/com/jarrydwafer/meter/RawStats.kt`
- Test: `android/app/src/test/java/com/jarrydwafer/meter/RawStatsTest.kt`

**Interfaces:**
- Produces:
  - `enum class Cfa { RGGB, GRBG, GBRG, BGGR }`
  - `data class CellStat(val y: Double, val clip: Double, val groups: Int)`
  - `data class RawResult(val y: Double, val clip: Double, val cells: List<CellStat>)`
  - `fun measureRaw(samples: ShortBuffer, width: Int, height: Int, rowStridePixels: Int, cfa: Cfa, black: Double, white: Double, crop: NormRect, quarterTurns: Int, maxGroups: Int = 100_000, gain: (Double, Double) -> Double = { _, _ -> 1.0 }): RawResult` where `crop` is in sensor coordinates and `gain` takes normalised sensor x, y.

- [ ] **Step 1:** Add the Kotlin Gradle plugin (a 2.2.x version that works with AGP 8.13) and apply `org.jetbrains.kotlin.android`, JVM target matching the Java level Capacitor uses.
- [ ] **Step 2:** Write failing tests in `RawStatsTest`:
  - `uniformGreyGivesNormalisedGreen`: all sites 511, black 0, white 1022 → `y == 0.5 ± 1e-9`, `clip == 0.0`.
  - `onlyGreenSitesCountForEachCfa`: for each `Cfa`, green sites 100, others 900, white 1000 → `y == 0.1 ± 1e-9`.
  - `blackIsSubtracted`: sites 164, black 64, white 1064 → `y == 0.1 ± 1e-9`.
  - `belowBlackNoiseIsNotClampedPerSite`: greens alternate black−2 and black+6 → `y == 2/(white−black)`.
  - `allBelowBlackGivesZero`: all sites below black → `y == 0.0`, no NaN.
  - `clipCountsGroupWithAnySiteAt98Percent`: one red site per chosen group at 0.98 × white → `clip` equals that group share.
  - `gainDividesValues`: `gain = 2.0` → half the `y`.
  - `cellsFollowUprightLayout`: with `quarterTurns = 1`, a bright sensor region at low x, high y lands in upright cell 0.
  - `tinyCropStillFillsEveryCell`: crop of 0.01 × 0.01 → all nine `groups > 0`.
  - `groupCountRespectsMaximum`: full 4080 × 3060 frame → total groups ≤ `maxGroups`.
- [ ] **Step 3:** Run `cd android && ./gradlew :app:testDebugUnitTest --tests '*RawStatsTest*'`. Expected: fails to compile (no `measureRaw`).
- [ ] **Step 4:** Implement `measureRaw`. Aligned 2 × 2 groups on an even grid step chosen from `maxGroups`. Read samples as unsigned 16-bit. Sum unclamped, clamp only the final `y` at 0.
- [ ] **Step 5:** Run the same command. Expected: PASS. (`NormRect` comes from Task 2; create that data class first if compiling needs it.)

### Task 2: Frame geometry

**Files:**
- Create: `android/app/src/main/java/com/jarrydwafer/meter/FrameGeometry.kt`
- Test: `android/app/src/test/java/com/jarrydwafer/meter/FrameGeometryTest.kt`

**Interfaces:**
- Produces:
  - `data class NormRect(val x: Double, val y: Double, val w: Double, val h: Double)`
  - `fun quarterTurns(sensorOrientation: Int, displayRotationDegrees: Int): Int` for a back camera: `((sensorOrientation - displayRotationDegrees + 360) % 360) / 90`
  - `fun uprightToSensor(rect: NormRect, turns: Int): NormRect`
  - `fun sensorToUpright(x: Double, y: Double, turns: Int): Pair<Double, Double>`; one clockwise turn maps `(x, y)` to `(1 - y, x)`
  - `fun cellIndex(uprightX: Double, uprightY: Double, crop: NormRect): Int` returning 0 to 8, row by row, clamped to the grid

- [ ] **Step 1:** Write failing tests:
  - `portraitOnS24IsOneTurn`: `quarterTurns(90, 0) == 1`; `landscapeIsZeroTurns`: `quarterTurns(90, 90) == 0`.
  - `uprightTopLeftMapsToSensor`: `uprightToSensor(NormRect(0.0, 0.0, 0.5, 0.25), 1) == NormRect(0.0, 0.5, 0.25, 0.5)`.
  - `roundTripForAllTurns`: sensor point → upright → back through the inverse, turns 0 to 3.
  - `spotCellStaysUnderFingerWhenRotated`: for turns 0 to 3, the upright centre of cell 2 maps to sensor and back to cell 2.
  - `cellIndexClampsEdges`: point at crop's far corner → 8.
- [ ] **Step 2:** Run `./gradlew :app:testDebugUnitTest --tests '*FrameGeometryTest*'`. Expected: FAIL.
- [ ] **Step 3:** Implement the functions.
- [ ] **Step 4:** Run tests for both classes. Expected: PASS.

### Task 3: Plugin shell, camera list and dump

**Files:**
- Create: `android/app/src/main/java/com/jarrydwafer/meter/MeterPlugin.kt`, `docs/camera-s24.json`
- Modify: `android/app/src/main/java/com/jarrydwafer/meter/MainActivity.java`

**Interfaces:**
- Produces: `@CapacitorPlugin(name = "SapkMeter", permissions = camera alias)` with `listCameras()` → `{cameras: [{id, name, facing, N, focal, sensorW, sensorH, rawW, rawH, tMin, tMax, isoMin, isoMax, manual, raw, cfa, orientation, physicalIds}]}` and `dumpCharacteristics()` → `{model, cameras: {id: {key: value}}}`.

- [ ] **Step 1:** Implement both methods and register the plugin in `MainActivity` before `super.onCreate`. `listCameras` returns back cameras only.
- [ ] **Step 2:** Run `npm run phone`. Expected: installs and opens.
- [ ] **Step 3:** Through the web view debugger (`adb forward` to `webview_devtools_remote`), call both methods. Expected: camera 0 reports f/1.8, 5.4 mm, `manual: true`, `raw: true`, `cfa: "GBRG"`.
- [ ] **Step 4:** Save the dump to `docs/camera-s24.json`.

### Task 4: Camera session and readings

**Files:**
- Create: `android/app/src/main/java/com/jarrydwafer/meter/CameraProfile.kt`
- Modify: `MeterPlugin.kt`

**Interfaces:**
- Consumes: `measureRaw`, `NormRect`, `uprightToSensor`, `quarterTurns`.
- Produces:
  - `object CameraProfile { fun blackLevel(model: String, cameraId: String, iso: Int, reported: Double): Double; fun shadingGain(model: String, cameraId: String): ((Double, Double) -> Double)? }`, starting with reported black and no gain.
  - Plugin methods `start({cameraId, crop:{id,x,y,w,h}})`, `stop()`, `setExposure({t, S})`, `setAuto()`, `setCrop({id,x,y,w,h})`.
  - Event `reading`: `{frame, timestamp, N, t, S, boost, physicalId, cropId, crop, Y, clip, cells:[{Y, clip, n}], black, white, shadingApplied}`. Event `error`: `{message}`.

- [ ] **Step 1:** Implement the session per the spec: logical id, zoom ratio 1, RAW_SENSOR full size plus YUV 1440 × 1080, background threads, frame duration `max(1/30 s, t)`, `lensShadingMapMode` on.
- [ ] **Step 2:** Match image and result by `SENSOR_TIMESTAMP`; analyse about 10 frames per second; drop frames when the active physical id is not the main camera's.
- [ ] **Step 3:** Close on `handleOnPause`, reopen on `handleOnResume` if it was running; send `error` on disconnect.
- [ ] **Step 4:** `npm run phone`, then from the debugger start camera 0 and set `t = 1/250, S = 100`. Expected: readings arrive, reported `t` and `S` match, and changing `t` by one stop moves `Y` about 2×.
- [ ] **Step 5:** Log whether `STATISTICS_LENS_SHADING_CORRECTION_MAP` is present. Background the app and return. Expected: readings resume.

### Task 5: Preview frames

**Files:** Modify `MeterPlugin.kt`.

**Interfaces:**
- Produces: event `frame`: `{jpeg, w, h, cropId}`, long side about 640 px, upright, cropped to the current crop, greyscale, at most about 15 per second, skipped while the previous encode runs.

- [ ] **Step 1:** Encode from the YUV luma plane (crop, rotate, downscale, neutral chroma, JPEG).
- [ ] **Step 2:** `npm run phone`; from the debugger measure event rate and size for 10 s. Expected: at least 10 per second, under about 60 KB each, readings still about 10 per second.

### Task 6: Page metering source

**Files:** Modify `www/index.html` (`startCamera` to `maybeRange`, `captureShot`, `renderCaps`, Setup fields, `currentEV`, calibration store).

**Interfaces:**
- Consumes: plugin methods and events from Tasks 3 to 5.
- Produces:
  - `const Meterer = CAP.Plugins.SapkMeter or null`, and `Source` objects with `start(id)`, `stop()`, `setExposure(t, S)`, `setAuto()`, `setCrop(crop)`, `caps`.
  - `st.running` replacing camera-running checks on `st.track`; `st.source` is `'raw'` or `'browser'`.
  - `activeCal()` returning `{k, C}`: `cfg.calBySource['<model>/<id>/raw']` for native, otherwise `cfg.k`, `cfg.C`.
  - `shot.phone` gains `source, camera, physicalId, crop, clip, black, shadingApplied`; calibration points gain `source`.

- [ ] **Step 1:** Wrap today's browser code as the browser source, with no behaviour change.
- [ ] **Step 2:** Add the native source: readings feed `handleStats`, frames decode to an `ImageBitmap` for `drawView` and the thumbnail, `N` and equivalent focal length come from `listCameras` (`focal × 43.27 × 0.8 / sensor long side`, matching `PHONE_LONG`).
- [ ] **Step 3:** Native ranging: window ±1.5 stops, shutter up to 1/10 s, `applyExposure` resolves on the first reading showing the new values (timeout 1.5 s).
- [ ] **Step 4:** Fall back to the browser source if the plugin is missing, the camera lacks manual or RAW, or `start` rejects; log the reason.
- [ ] **Step 5:** `npm run phone`. On the phone check through the debugger and screenshots: reading and preview, each lens and format, spot cells, hold, locked and auto, saved shot with new fields, lens change drops stale readings, dark scene gives no NaN, offline start, refused permission falls back.
- [ ] **Step 6:** Run the website with `npm run web` in desktop Chrome with a fake camera. Expected: browser metering unchanged, no console errors.

### Task 7: Native linearity test

**Files:** Modify `www/index.html` (`runSweep`, `sweepVerdict`, `renderSweep`, AE test text).

**Interfaces:**
- Produces: `nativeSweepVerdict(fit)`: pass when slope is 0.95 to 1.05, `span >= 4.9`, `r2 >= 0.995`; `st.results.sweep.source`.

- [ ] **Step 1:** Native sweep: six steps over five stops, brightest near `Y = 0.6`, darkest near 0.02, 16 settled readings each. Shutter sweep at fixed ISO, then ISO 100 to 3200 at fixed shutter.
- [ ] **Step 2:** Keep browser steps and limits. Native AE test states that each reading carries its own values.
- [ ] **Step 3:** `npm run phone` and run the sweep indoors as a dry run. Expected: completes and reports both fits. Not the acceptance result.

### Task 8: Black level (tonight, phone camera-down)

**Files:** Modify `CameraProfile.kt`. Create `docs/camera-s24.md`.

- [ ] **Step 1:** With Jarryd's phone camera-down on a dark surface, capture at ISO 25, 100, 400, 1600, 3200 at 1/30 s and 1/250 s. Record mean and spread per setting (a debug-only `rawLevels` output in `reading` is acceptable).
- [ ] **Step 2:** Apply the spec's rule: a pedestal goes in `CameraProfile`; values at zero with clipped noise set a trusted floor for `Y`.
- [ ] **Step 3:** Record the numbers and the decision in `docs/camera-s24.md`, then rebuild and confirm the dark reading.

### Task 9: Daylight acceptance (tomorrow)

**Files:** Modify `CameraProfile.kt` if needed, `docs/camera-s24.md`, `docs/NATIVE_ANDROID_BRIEF.md` (sections 9 and 12).

- [ ] **Step 1:** Phone propped facing a plain surface in steady daylight. Flat-field capture over the 3 × 3 cells. If corners differ by more than 0.1 stop and no map is delivered, fit and store a radial correction, then re-check.
- [ ] **Step 2:** Run the sweep. Expected: shutter and ISO slopes each 1.00 ± 0.05 over five stops. Record all numbers in `docs/camera-s24.md`.
- [ ] **Step 3:** Update the brief's section 9 and status log with what was verified on the phone and what is left.
