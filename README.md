# Indoor Lens

Indoor Lens is a standalone Android demo for offline door and indoor object
detection. The screen-reader results card and **Read results aloud** describe
visible doors first, including their position in the camera view. Regular scans
do not trigger speech or run OCR.

- **Find a door** gives one result per request. It tries the small door model
  first and can say “Possible door” when a candidate repeats without enough
  evidence for confirmation.
- **Read door sign** runs OCR only on request. Center a door to hear readable
  text near it. If the app cannot identify a clear target or read an unambiguous
  sign, it reports that outcome.
- **How far?** takes one approximate measurement on an ARCore Depth-capable
  phone. Center a door and move the phone slightly sideways. The app samples
  depth near the door frame and speaks a distance only when two independent
  readings agree. It can report “Distance unavailable,” including for glass.
  The regular camera resumes when the measurement closes.

## Disabled AR prototype

The demo opens directly to the regular camera. It follows scene motion between
detector runs to keep the overlay aligned. AR pinning is disabled in the demo
because testing produced misplaced and drifting markers. The prototype remains
in the source for development. Two consistent, confident detections with
valid depth or a tracked surface create a small world-anchored
marker. Lower-confidence door candidates require three consistent observations.
Move away and look back to see the marker at its remembered location.
The prototype uses the existing detectors and saved-name library;
it does not draw a sample's projected outline. AR mode does not currently run
OCR or offer sample enrollment; use **Camera** to return to those features.

Markers represent stationary locations. A dim **remembered** label means the
object has not been confirmed within four seconds; it is not a fresh detection.
Tracking loss hides anchored markers, while fresh detector boxes remain
available as **live** results. Live boxes are screen detections and are cleared
when stale or when tracked camera motion makes them unreliable. Missing depth
does not stop detection. A world-space ray from the captured camera pose can
use a tracked surface when dense depth is unavailable; doors require a vertical
plane for this fallback. No arbitrary placement distance is assumed.
Objects that move or doors that swing open
will need fresh detection; the marker does not track their motion. Glass can
give unreliable depth. **Clear pins** starts over. Up to eight markers are kept,
and markers not confirmed for two minutes expire. They do not persist after
the AR screen is closed.

AR uses one serial analysis worker, targets 750 ms between scan starts
(1.1 seconds at moderate thermal throttling), and caps the
camera target at 30 fps, preferring a CPU image stream close to 640 pixels wide
to reduce tracking load. The detector analyzes the visible preview crop. Image conversion and inference run
off the rendering thread. A minimum 150 ms idle period follows each normal AR
analysis, or 200 ms at moderate thermal throttling. Battery Saver targets at
least 1.6 seconds between scan starts; severe and critical heat retain longer
breaks. If a door’s center lacks depth, agreeing measurements from other points
inside its box can supply an estimate. Other objects in a scan do not erase a
door’s recent placement evidence. Brief tracking pauses do not immediately erase candidate evidence,
but no new pin is created while tracking is paused. It captures pose, depth and image coordinates together
before inference, so a later camera pose is not used to place old detections.
These limits do not establish a battery-life or thermal benchmark; measure on
the intended handset. The regular CameraX mode remains available without AR.
Google Play Services for AR must be installed and may require an update.
No Cloud Anchors or cross-session localization is used.

## Saved door labels

Tap a visible door box or its label to save a named door, such as **Cabin 1
door**. Check the preview and save a sample. For another angle, tap the same
door from the new position and select its existing label. The chooser shows
the number of saved samples. Labels and photos persist locally after restart.
The demo supports 20 labels with up to 12 samples each.

Saved names appear on detected doors and in **Read results aloud** after ORB features
match a saved sample with geometric verification. A bounded SIFT fallback handles
harder changes in angle or scale. Matching only names a fresh detector result;
it never creates an object box, expands its bounds, or trains the detector.
New samples and matching queries use the detector's door crop without added
surrounding padding. Existing samples remain saved and can still supply names.
If the detector misses a door, a saved sample cannot create a replacement box.
Detector boxes appear before saved-name matching finishes unless a saved name
is already displayed, avoiding a brief generic-label flash.
Include distinctive details
in each view. Repeated or featureless glass panels can remain unrecognized or
ambiguous. Collect front, left and right views for each door.

The app can detect doors, stairs, ramps, chairs, tables, couches, cabinets,
refrigerators, windows, and poles. Confirmed doors receive numbers and keep
them while their tracks can be matched. New tentative detections appear without
a number. Between detector results, short-term camera
motion is estimated per box when enough features agree. A door can keep its
dimmed box, number, and label for up to two missed scans while its local
features still support the box. After a tracking break, only a fresh, closely
matching detection can recover the prior number. Read results aloud describes held
doors as last seen.

Use **Share scan logs** in the camera header to export the latest 500 events
from the current session as a text attachment. The report includes scan
timings, detection counts, temporary door numbers, motion status, and outcomes
from requested door search, sign reading, and depth measurement. It
contains no camera images, recognized text, or saved door names. You can share
after pausing the camera. Starting a new scan session clears the old history.

## Build and install

Use JDK 17 or 21 and Android SDK 36. The minimum Android version is 8, and the
APK targets devices with a rear camera and an ARM64 or x86-64 processor.
The manifest declares ARCore required for distribution. **How far?** also
checks for Raw Depth support at runtime.

From the repository root, copy the navigation checkpoint described below to
`app/src/main/assets/indoor_detector.onnx` before building. The model weights
are kept outside this source repository. The navigation checkpoint is needed
for regular object detection.

```powershell
New-Item -ItemType Directory -Force app/src/main/assets | Out-Null
Copy-Item 'C:\path\to\best.onnx' app/src/main/assets/indoor_detector.onnx
# Optional. Use the separate 320 px door checkpoint described under Model and phone load.
Copy-Item 'C:\path\to\door\best.onnx' app/src/main/assets/door_detector.onnx
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
```

Use `app-x86_64-debug.apk` for an x86-64 Android emulator. Launch **Indoor Lens**
and allow camera access. Gradle packages the supplied model files in the APK.
Saving a labeled sample stores its
cropped photo privately on the phone.
The application ID is `org.vicentric.indoorlens`, so it installs alongside
Vision Helper.

## Model and phone load

The demo reuses the project's existing 12-class YOLO11s navigation model
(`vision_assistant/training_runs/yolo11s_navigation_finetune/weights/best.onnx`).
The optional 320 px YOLO11n checkpoint
(`vision_assistant/runs/detect/training_runs/door_yolo11n/weights/best.onnx`)
can look for narrow door panels when the main model finds fewer than two
doors. Its extra detections appear as “Possible door.” The extra pass is
skipped in Battery Saver or when Android reports moderate thermal throttling.
The navigation model accepts door scores from 0.30, marking scores below 0.40
as “Possible door.” Other object classes retain their 0.40 threshold. Tentative
doors are not held across missed frames.

A local 210-image comparison found 59 of 104 labeled doors with 40 unmatched
door predictions, versus 55 and 35 with the previous threshold. On a separate
243-image door-validation set, both found 112 of 123 doors; unmatched predictions
rose from 28 to 35. These sets were used to select this setting and are not an
independent final accuracy estimate. A tested 512 px specialist added false
predictions and about 130 ms per phone scan, so it is not bundled.

Door checkpoint SHA-256:
`6b605ee59abc0619b8f3cf0203e6040082c0a5a6b08ccea2fb94bfcebb446fd7`.

The navigation model uses a 640 px input to preserve small door details. CameraX
displays a continuous preview while one worker analyzes the latest frame with
two ONNX Runtime CPU threads. Object boxes can appear before saved-name matching
finishes. Regular camera mode targets 650 ms between scan
starts, with at least 80 ms idle after each scan. Moderate thermal throttling
targets one second between starts with 200 ms idle, rather than adding 2.4 seconds
after every scan. Battery Saver targets 1.6 seconds with 500 ms idle; severe and
critical heat retain longer breaks. A short SM-S721B check at moderate thermal
status measured about 1.0–1.06 seconds between starts versus about 3.1 seconds
before this change. This is an interval check, not a battery endurance test.
Pausing or leaving the app shuts down the camera and releases the
inference session once the current frame finishes.

Debug builds log time spent preparing each frame, detecting objects, and
matching saved names under the `IndoorLensLatency` logcat tag.

A 56-image desktop check from the existing navigation test split (36 images
with labeled doors, 20 without) found 33 of 39 labeled door boxes with 7 unmatched
predictions using the selected model. The faster 320 px door-only checkpoint
found 2 with 7 unmatched predictions. Both used a 0.40 score threshold and a
0.50 IoU match. Median model-only inference was about 242 ms versus 38 ms on the
desktop. This is a small comparison on the same images, and the smaller model
was trained for a different dataset. It does not measure phone performance.

On the demo handset, try a plain door, a room sign, two adjacent doors, a glass
door, a staircase, and a text-only poster. Check that the overlay stays aligned
and that Pause clears the results. Run for 10 minutes on the intended handset
to check camera responsiveness, heat, and battery use before relying on the
demo setup.

Detector SHA-256:
`95c8bd6d504dfdd77fee71919eadb0e3e7362c00c1b3780760c5cf43975d4acb`.
The export identifies its upstream license as
[Ultralytics AGPL-3.0](https://www.ultralytics.com/license). Text recognition
uses [bundled Google ML Kit](https://developers.google.com/ml-kit/vision/text-recognition/v2/android).
