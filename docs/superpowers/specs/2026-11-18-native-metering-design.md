# Milestone 2: native metering design

Status: waiting for Jarryd's approval. Date: 2026-11-18.
Parent document: `docs/NATIVE_ANDROID_BRIEF.md`, sections 5, 6, 7 and 9b.

## Why

The app should agree with a real camera meter. In the browser the frames are
tone-mapped before the page sees them (slope about 1.4 per stop), so the reading
depends on workarounds. A native plugin can read linear sensor data, with the
exact shutter and ISO of each frame.

## Goals

- In the installed app, metering comes from Camera2 RAW frames on the S24.
- **Done when:** the linearity test gives a slope of 1.00 ± 0.05 across five
  stops, for both shutter and ISO, on the main camera, measured on the phone.
- The interface looks and works as it does today, including lens crop, 3x3 spot
  cells, hold, locked and auto modes, and saving a shot.
- The website keeps its browser metering, unchanged in behaviour.

## Non-goals

- Calibration against the A7 (Milestone 3). Until then native readings use
  `C = 0` and **may be off by a constant amount**.
- The full-size shot photo, accounts and sync, and release signing.
- Support for other phone models beyond falling back to browser metering.

## Anti-goals

- A reading paired with the wrong exposure, the wrong lens crop or the wrong
  physical camera. Such a frame is dropped, never shown.
- Browser calibration values silently applied to native readings.
- Any visible redesign.

## What the phone reports (S24, `dumpsys media.camera`, 2026-11-18)

| Item | Main camera (id 0) |
|---|---|
| Hardware level | FULL, with MANUAL_SENSOR, READ_SENSOR_SETTINGS, RAW |
| Structure | Logical camera over physical 5 (main), 6 (3x), 2 (ultrawide) |
| Lens | 5.4 mm, f/1.8, sensor 8.16 × 6.12 mm |
| RAW | 4080 × 3060, GBRG, white level 1023, 30 fps |
| Shutter, ISO | 85 µs to 100 ms, ISO 25 to 3200 (analogue to 640) |
| Post-RAW boost | Fixed at 100, so it plays no part here |
| Black level | Reports 0 0 0 0. No per-frame value offered |
| Shading | Map mode can be requested. The map is not listed as a result |

## Approaches for the preview

1. **Streamed frames (chosen by Jarryd).** The plugin sends small greyscale
   JPEGs to the existing canvas. The page keeps one drawing path, so nothing
   visible changes. Costs some smoothness, a little lag and more battery.
2. Native preview behind a transparent web view. Smooth and cheap to run, but
   the page must become see-through, the native view must track the viewfinder,
   and thumbnails need new code.

Metering accuracy is the same either way.

## Design

### Parts

- `android/.../MeterPlugin.kt`: Capacitor plugin `SapkMeter`, camera session and
  page interface.
- `RawStats.kt`: pure code for Bayer statistics. No Android camera types.
- `FrameGeometry.kt`: pure code for crop and rotation between screen and sensor.
- `CameraProfile.kt`: measured black level and shading for the S24.
- `www/index.html`: a metering source interface with two implementations,
  browser (today's code) and native.
- New build dependency: the Kotlin Gradle plugin. Nothing else.

### Plugin interface

Methods:

- `listCameras()`: back cameras with id, name, N, focal length, sensor size,
  shutter and ISO ranges, and whether manual exposure and RAW are available.
- `dumpCharacteristics()`: full dump for every camera, as an app sees them.
- `start({cameraId, crop})`, `stop()`.
- `setExposure({t, S})`, `setAuto()`.
- `setCrop({id, x, y, w, h})`: normalised to the upright frame.

Events:

- `reading`, about 10 per second: `frame, timestamp, N, t, S, boost, physicalId,
  cropId, crop, Y, clip, cells: [9 × {Y, clip}], black, white, shadingApplied`.
- `frame`, up to about 15 per second: `jpeg (base64), w, h, cropId`.
- `error`: camera lost or disconnected.

### Camera session

- Open id 0 with zoom ratio 1. Two outputs: RAW_SENSOR at full size for metering
  and YUV 1440 × 1080 for the preview.
- Locked: auto-exposure off, with exposure time, sensitivity and frame duration
  set (frame duration is the longer of 1/30 s and the shutter). Auto:
  auto-exposure on. Both modes read the same way.
- Autofocus and white balance stay automatic.
- Every RAW image is matched to its capture result by sensor timestamp. `t`, `S`
  and `N` always come from that frame's result, never from what was requested.
- A frame is dropped if the active physical camera is not the main one, or if
  its crop id is out of date.
- The camera closes when the app is paused and reopens on resume.

### From RAW to Y

1. Read 16-bit values over the crop, sampling 2 × 2 Bayer groups on a grid (at
   most about 100,000 groups per reading, on a background thread).
2. `value = (raw - black) / (white - black)`.
3. Divide by the shading gain for that position, if one applies.
4. `Y` is the mean of the two green sites. Green is close to how a meter sees
   brightness and does not depend on white balance. Any constant difference from
   the A7 is absorbed by `C` in Milestone 3.
5. A group counts as clipped if any of its four sites is at or above 98% of
   white.
6. Totals and nine cells are computed in upright screen layout, so a spot cell
   matches what is under the finger in any phone orientation.

### Black level and vignetting: measure, do not assume

- **Black level.** Capture with the lens covered at ISO 25, 100, 400, 1600 and
  3200. If the mean is above zero, that pedestal goes in `CameraProfile`, by ISO
  if it varies. If it sits at zero with clipped noise, the phone has already
  subtracted it, and dark readings get a floor below which they are not trusted.
- **Vignetting.** Request the shading map and use it if it arrives. If not, take
  a flat-field capture of an evenly lit plain surface. If corners are already
  within 0.1 stop of the centre, nothing is needed. Otherwise fit a radial
  correction and store it in `CameraProfile`.
- Results and the camera dump go in `docs/camera-s24.md` and
  `docs/camera-s24.json`.

### Auto-ranging

Same logic as `maybeRange`: move exposure when the metered area is clipped or too
dark. Linear data needs no null metering, so the native window widens to ±1.5
stops around 0.18. Exposure may run to 1/10 s before ISO rises. The fixed settle
timer is replaced by waiting for a frame whose result shows the new values.

### Page

- The source interface: `start, stop, setExposure, setAuto, setCrop, caps`.
- The app uses the native source when `SapkMeter` exists and the camera offers
  manual exposure and RAW. If not, or if starting fails, it logs why and uses
  the browser source.
- `st.track` checks become one "camera is running" check.
- `drawView` and the thumbnail in `captureShot` draw from the newest decoded
  frame or from the video. A frame still decoding causes the next to be skipped.
- `handleStats` receives native cells in the shape it already uses.
- `N` and the 35 mm equivalent focal length come from the camera in the app
  (about 22.9 mm for the main camera). Their Setup fields are read-only there.

### Stored data (agreed in brief 9c, question 9)

- Calibration per device and source: `cfg.calBySource['SM-S921B/0/raw'] = {k: 1,
  C: 0}`. The existing `cfg.k` and `cfg.C` remain the browser's values.
- Calibration points gain `source`. Points without it count as browser points.
- `shot.phone` gains `source, camera, physicalId, crop, clip, black,
  shadingApplied`. Older shots stay valid.

### Linearity test

- Native sweep in the existing Tests tab: six steps covering five stops, with the
  brightest step near Y = 0.6 and the darkest near 0.02, 16 frames per step.
- Shutter sweep at fixed ISO, then ISO sweep (100 to 3200) at fixed shutter.
- Pass: slope 0.95 to 1.05, span at least 4.9 stops, R² at least 0.995.
- The browser test keeps its current steps and limits.
- The auto-exposure freshness test does not apply natively, since every reading
  carries its own values, and says so.

## Verification

- JUnit tests for `RawStats` and `FrameGeometry` (JUnit is already in the build).
- On the S24: install, reading and preview in all lens and spot settings, locked
  and auto, pause and resume, a saved shot with the new fields, offline start.
- On the S24: the linearity test for both sweeps, with the numbers recorded.
- In desktop Chrome: the website still meters through the browser path.

## What Jarryd needs to do (about 10 minutes, phone on USB)

1. Lay the phone camera-down on a dark surface for the black level capture.
2. Prop it facing a plain, evenly lit surface in steady light. Daylight is best,
   because mains lighting can flicker at short shutter speeds.

The Sony A7 is not needed for this milestone.

## Risks

- The S24's RAW may be partly processed. The sweep and dark captures will show
  it. If the slope misses, stop and report rather than adjust the numbers.
- Sending frames through the bridge may stutter. Lower the size or rate first.
- Heat and battery from RAW at 30 fps. Drop the capture rate if needed.

## Left to the builder

Exact Kotlin version compatible with AGP 8.13 and Gradle 8.14, thread layout,
JPEG quality, and preview size (long side about 640 px).
