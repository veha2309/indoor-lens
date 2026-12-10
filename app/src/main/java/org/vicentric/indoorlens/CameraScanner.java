package org.vicentric.indoorlens;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import androidx.camera.core.ImageProxy;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.function.BiConsumer;

final class CameraScanner implements AutoCloseable {

    private final Context context;
    private final PowerManager power;
    private final boolean debugTiming;
    private final DoorLibrary library;
    private final java.util.function.Consumer<String> diagnostics;
    private Bitmap latestFrame;
    private long latestTime;
    private final DoorNameCache nameCache = new DoorNameCache();
    private long lastDoorPass, lastConflictPass;
    private long lastDoorRecovery, lastFocusedCrop, previousThumbnailAt;
    private byte[] previousThumbnail;
    private java.util.List<Findings.ObjectHit> latestObjects = Collections.emptyList();
    private com.google.mlkit.vision.text.TextRecognizer ocr;
    private IndoorDetector detector;
    private IndoorDetector doorDetector;
    private boolean detectorFailed;
    private boolean doorDetectorUnavailable;
    private volatile long readyAt;
    private PreviewMotion.Sample previousMotion;
    private java.util.List<Findings.ObjectHit> previousElevation = Collections.emptyList();
    private long previousElevationAt;
    private final DoorStabilizer stabilizer = new DoorStabilizer();

    CameraScanner(Context context, DoorLibrary library, java.util.function.Consumer<String> diagnostics) {
        this.library = library;
        this.diagnostics = diagnostics;
        this.context = context.getApplicationContext();
        power = context.getSystemService(PowerManager.class);
        debugTiming = (context.getApplicationInfo().flags
                & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    boolean ready(long now) {
        return now >= readyAt;
    }

    void samplesChanged() {
        nameCache.clear();
    }

    static Bitmap snapshot(ImageProxy image) {
        var raw = image.toBitmap();
        Bitmap result = raw;
        try {
            var crop = image.getCropRect();
            var rotation = new Matrix();
            rotation.postRotate(image.getImageInfo().getRotationDegrees());
            result = Bitmap.createBitmap(raw, crop.left, crop.top, crop.width(), crop.height(), rotation, true);
            return result;
        } finally {
            if (result != raw) {
                raw.recycle();
            }
        }
    }

    /**
     * The worker owns the captured bitmap from entry to completion.
     */
    void analyze(Bitmap frame, long timestamp, PreviewMotion tracker, PreviewMotion.Sample motion,
            boolean focusDoor, boolean fallbackDoor, java.util.function.BooleanSupplier readSign,
            BiConsumer<Findings.Scene, Boolean> publish,
            java.util.function.Consumer<String> publishSign) {
        try {
            long frameReady = SystemClock.elapsedRealtime();
            byte[] thumbnail = lumaThumbnail(frame);
            boolean steady = timestamp - previousThumbnailAt <= 2200 && DoorStabilizer.looksSteady(previousThumbnail, thumbnail);
            previousThumbnail = thumbnail;
            previousThumbnailAt = timestamp;
            var objects = Collections.<Findings.ObjectHit>emptyList();
            boolean objectsOk = false;
            int thermal = android.os.Build.VERSION.SDK_INT >= 29 ? power.getCurrentThermalStatus() : 0;
            boolean focusedPass = focusDoor && !doorDetectorUnavailable;
            boolean primaryRan = false, cropRan = false;
            int cropHits = 0;
            try {
                if (focusedPass) {
                    try {
                        if (doorDetector == null) {
                            doorDetector = new IndoorDetector(context, "door_detector.onnx", 320);
                        }
                        // The specialist contributes candidates. Keep the same uncertainty as in live scanning.
                        objects = Findings.withDoorDetections(Collections.emptyList(), doorDetector.detectDoors(frame));
                        if (objects.isEmpty() && !reducedRate() && timestamp - lastFocusedCrop >= 500) {
                            lastFocusedCrop = timestamp;
                            cropRan = true;
                            objects = detectDoorCrop(frame);
                            cropHits = objects.size();
                        }
                        objectsOk = true;
                    } catch (Exception | LinkageError failure) {
                        doorDetectorUnavailable = true;
                        diagnostics.accept("door_detector_error=" + failure.getClass().getSimpleName());
                    }
                }
                if (!detectorFailed && (!objectsOk || (fallbackDoor
                        && objects.stream().noneMatch(hit -> hit.isDoor() && !hit.tentative())))) {
                    if (detector == null) {
                        detector = new IndoorDetector(context, "indoor_detector.onnx", 640);
                    }
                    primaryRan = true;
                    var general = detector.detect(frame);
                    objects = focusedPass
                            ? Findings.withDoorDetections(general, objects).stream().filter(Findings.ObjectHit::isDoor)
                                    .collect(java.util.stream.Collectors.toList())
                            : general;
                    objectsOk = true;
                }
            } catch (Exception | LinkageError e) {
                detectorFailed = true;
                Log.e("IndoorLens", "Object detection is unavailable", e);
                diagnostics.accept("detector_error=" + e.getClass().getSimpleName());
            }
            long primaryReady = SystemClock.elapsedRealtime();
            long doors = objects.stream().filter(hit -> hit.isDoor() && !hit.tentative()).count();
            boolean strongDoor = objects.stream()
                    .anyMatch(hit -> hit.isDoor() && !hit.tentative() && hit.score() >= .55f);
            boolean specialistRan = focusedPass, conflictRan = false, recoveryRan = false;
            int recoveredCandidates = 0;
            if (!focusDoor && objectsOk && !strongDoor && !power.isPowerSaveMode()
                    && thermal < PowerManager.THERMAL_STATUS_SEVERE && !doorDetectorUnavailable
                    && (doors == 0 || (doors == 1 && !reducedRate() && timestamp - lastDoorPass >= 1400))) {
                try {
                    if (doorDetector == null) {
                        doorDetector = new IndoorDetector(context, "door_detector.onnx", 320);
                    }
                    lastDoorPass = timestamp;
                    specialistRan = true;
                    int w = frame.getWidth(), h = frame.getHeight();
                    boolean specialistFoundDoor = false;
                    if (steady && doors < 2 && thermal < PowerManager.THERMAL_STATUS_MODERATE
                            && timestamp - lastDoorRecovery >= 1350) {
                        lastDoorRecovery = timestamp;
                        recoveryRan = true;
                        var standard = doorDetector.doorCandidates(frame, .85f);
                        var normal = standard.stream().filter(hit -> hit.score() >= .36f)
                                .collect(java.util.stream.Collectors.toList());
                        specialistFoundDoor = !normal.isEmpty();
                        java.util.List<Findings.ObjectHit> extra;
                        if (specialistFoundDoor) {
                            extra = Collections.emptyList();
                        } else if (standard.isEmpty() && doors == 0) {
                            cropRan = true;
                            extra = detectDoorCrop(frame);
                            cropHits = extra.size();
                        } else {
                            extra = Findings.recoverDoorCandidates(
                                    objects, standard, doorDetector.doorCandidates(frame, .5f), w, h);
                        }
                        var merged = Findings.withDoorDetections(objects, normal);
                        objects = Findings.withDoorDetections(merged, extra);
                        recoveredCandidates = Math.max(0, objects.size() - merged.size());
                    } else {
                        var detected = doorDetector.detectDoors(frame);
                        specialistFoundDoor = !detected.isEmpty();
                        objects = Findings.withDoorDetections(objects, detected);
                    }
                    if (!specialistFoundDoor && !recoveryRan && timestamp - lastConflictPass >= 1900) {
                        var competing = objects.stream()
                                .filter(hit -> Findings.uprightElevation(hit, w, h))
                                .collect(java.util.stream.Collectors.toList());
                        if (!competing.isEmpty()) {
                            lastConflictPass = timestamp;
                            conflictRan = true;
                            var supported = doorDetector.checkUprightDoor(frame).stream()
                                    .filter(door -> competing.stream()
                                            .anyMatch(other -> other.box().iou(door.box()) >= .52f))
                                    .collect(java.util.stream.Collectors.toList());
                            objects = Findings.withDoorDetections(objects, supported);
                        }
                    }
                } catch (java.io.FileNotFoundException e) {
                    doorDetectorUnavailable = true;
                    Log.i("IndoorLens", "Optional door detector is not bundled");
                } catch (Exception | LinkageError e) {
                    doorDetectorUnavailable = true;
                    Log.w("IndoorLens", "Door detector is unavailable", e);
                    diagnostics.accept("door_detector_error=" + e.getClass().getSimpleName());
                }
            }
            objects = Findings.resolveDoorConflicts(objects, frame.getWidth(), frame.getHeight());
            var preceding = previousMotion;
            previousMotion = motion;
            var raw = objects;
            var accepted = new ArrayList<Findings.ObjectHit>();
            for (var hit : raw) {
                if (!Findings.isElevation(hit) || (preceding != null && timestamp - previousElevationAt <= 2000
                        && previousElevation.stream().anyMatch(last -> {
                            if (!last.label().equals(hit.label())) {
                                return false;
                            }
                            var predicted = tracker.project(last.box(), preceding, motion);
                            return predicted == null ? last.box().iou(hit.box()) >= .7f
                                    : predicted.iou(hit.box()) >= .45f;
                        }))) {
                    accepted.add(hit);
                }
            }
            previousElevation = raw.stream().filter(Findings::isElevation).collect(java.util.stream.Collectors.toList());
            previousElevationAt = timestamp;
            var detected = stabilizer.update(
                    new Findings.Scene(accepted, Collections.emptyList(), objectsOk, false),
                    thumbnail, timestamp, preceding == null || motion.from(preceding) == null
                    ? null : box -> tracker.project(box, preceding, motion),
                    box -> preceding == null ? null : tracker.projectTracked(box, preceding, motion));
            if (latestFrame != null) {
                latestFrame.recycle();
            }
            latestFrame = frame.copy(Bitmap.Config.ARGB_8888, false);
            latestTime = timestamp;
            latestObjects = detected.objects();
            long objectsReady = SystemClock.elapsedRealtime();
            publish.accept(detected, !focusDoor);
            if (readSign.getAsBoolean()) {
                var door = DoorSearch.signTarget(detected.objects());
                if (door != null) {
                    publishSign.accept(readDoorSign(frame, door.box()));
                }
            }
            long namesStarted = SystemClock.elapsedRealtime();
            int[] nameChecks = {0};
            var names = !focusDoor && library.hasSamples() ? nameCache.verify(detected.objects(), timestamp, motion, tracker::project, hit -> {
                nameChecks[0]++;
                Bitmap sample = doorCrop(frame, hit.box());
                try {
                    return library.recognize(sample);
                } catch (RuntimeException | LinkageError e) {
                    diagnostics.accept("name_match_error=" + e.getClass().getSimpleName());
                    return "";
                } finally {
                    sample.recycle();
                }
            }) : java.util.Collections.<Findings.ObjectHit, String>emptyMap();
            long labelsReady = SystemClock.elapsedRealtime();
            var classes = new java.util.TreeMap<String, Integer>();
            for (var hit : raw) {
                classes.merge(hit.label(), 1, Integer::sum);
            }
            diagnostics.accept("scan=" + timestamp + " input=" + frame.getWidth() + "x" + frame.getHeight()
                    + " detected=" + classes + " elevation_waiting=" + (raw.size() - accepted.size())
                    + " thermal=" + thermal + " objects_ok=" + objectsOk + " door_search=" + focusDoor
                    + " prepare_ms=" + (frameReady - timestamp) + " detect_ms=" + (objectsReady - frameReady)
                    + " primary_ms=" + (primaryReady - frameReady) + " door_pass=" + specialistRan + " conflict_pass=" + conflictRan
                    + " primary_ran=" + primaryRan + " door_crop=" + cropRan + " crop_candidates=" + cropHits
                    + " door_recovery=" + recoveryRan + " recovered_candidates=" + recoveredCandidates
                    + " name_checks=" + nameChecks[0] + " names_ms=" + (labelsReady - namesStarted)
                    + " total_ms=" + (labelsReady - timestamp));
            if (!focusDoor) {
                publish.accept(new Findings.Scene(detected.objects(), Collections.emptyList(), objectsOk, false, names), false);
            }
            if (debugTiming) {
                Log.d("IndoorLensLatency", "scan_start_ms=" + timestamp
                        + " prepare_ms=" + (frameReady - timestamp)
                        + " objects_ms=" + (objectsReady - frameReady)
                        + " labels_ms=" + (labelsReady - namesStarted)
                        + " frame_to_objects_ms=" + (objectsReady - timestamp)
                        + " frame_to_complete_ms=" + (labelsReady - timestamp));
            }
        } finally {
            frame.recycle();
            long finished = SystemClock.elapsedRealtime();
            readyAt = ScanCadence.nextReady(timestamp, finished,
                    android.os.Build.VERSION.SDK_INT >= 29 ? power.getCurrentThermalStatus() : 0,
                    power.isPowerSaveMode(), false);
        }
    }

    private java.util.List<Findings.ObjectHit> detectDoorCrop(Bitmap frame) throws ai.onnxruntime.OrtException {
        var region = DoorSearch.SEARCH_REGION;
        int width = frame.getWidth(), height = frame.getHeight();
        int left = (int) (region.left() * width), top = (int) (region.top() * height);
        int right = (int) Math.ceil(region.right() * width), bottom = (int) Math.ceil(region.bottom() * height);
        var actual = new Findings.Box((float) left / width, (float) top / height,
                (float) right / width, (float) bottom / height);
        var crop = Bitmap.createBitmap(frame, left, top, right - left, bottom - top);
        try {
            var hits = new ArrayList<Findings.ObjectHit>();
            for (var candidate : doorDetector.detectDoors(crop)) {
                var mapped = DoorSearch.fromCrop(candidate, actual, width, height);
                if (mapped != null) {
                    hits.add(mapped);
                }
            }
            return hits;
        } finally {
            if (crop != frame) {
                crop.recycle();
            }
        }
    }

    private String readDoorSign(Bitmap frame, Findings.Box door) {
        var region = DoorSearch.signRegion(door);
        var crop = doorCrop(frame, region);
        long started = SystemClock.elapsedRealtime();
        try {
            if (ocr == null) {
                ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
            }
            var result = Tasks.await(ocr.process(InputImage.fromBitmap(crop, 0)));
            var candidates = new ArrayList<String>();
            for (var block : result.getTextBlocks()) {
                candidates.add(block.getText());
            }
            String sign = DoorSearch.unambiguousSign(candidates);
            diagnostics.accept("sign_ocr outcome=" + (sign.isEmpty() ? "unreadable" : "text")
                    + " blocks=" + candidates.size() + " ocr_ms=" + (SystemClock.elapsedRealtime() - started));
            return sign;
        } catch (Exception failure) {
            diagnostics.accept("sign_ocr outcome=error error=" + failure.getClass().getSimpleName());
            return "";
        } finally {
            crop.recycle();
        }
    }

    Bitmap captureDoor(Findings.ObjectHit selected) {
        if (latestFrame == null || SystemClock.elapsedRealtime() - latestTime > 2500
                || selected.held() || latestObjects.stream().noneMatch(
                hit -> hit.isDoor() && !hit.held() && hit.box().iou(selected.box()) > .8f)) {
            throw new IllegalStateException("Hold the camera steady and tap the door again.");
        }
        return doorCrop(latestFrame, selected.box());
    }

    private static Bitmap doorCrop(Bitmap frame, Findings.Box box) {
        // Sample context must never become an object boundary. Use the detector crop.
        float margin = 0f;
        int left = Math.max(0, (int) ((box.left() - margin) * frame.getWidth()));
        int top = Math.max(0, (int) ((box.top() - margin) * frame.getHeight()));
        int right = Math.min(frame.getWidth(), (int) Math.ceil((box.right() + margin) * frame.getWidth()));
        int bottom = Math.min(frame.getHeight(), (int) Math.ceil((box.bottom() + margin) * frame.getHeight()));
        Bitmap cropped = Bitmap.createBitmap(frame, left, top, right - left, bottom - top);
        return cropped == frame ? frame.copy(Bitmap.Config.ARGB_8888, false) : cropped;
    }

    private boolean reducedRate() {
        return power.isPowerSaveMode() || (android.os.Build.VERSION.SDK_INT >= 29
                && power.getCurrentThermalStatus() >= PowerManager.THERMAL_STATUS_MODERATE);
    }

    static byte[] lumaThumbnail(Bitmap frame) {
        final int side = 24;
        var thumbnail = Bitmap.createScaledBitmap(frame, side, side, true);
        int[] pixels = new int[side * side];
        thumbnail.getPixels(pixels, 0, side, 0, 0, side, side);
        if (thumbnail != frame) {
            thumbnail.recycle();
        }
        byte[] luma = new byte[pixels.length];
        for (int i = 0; i < pixels.length; i++) {
            int pixel = pixels[i];
            int red = (pixel >>> 16) & 255, green = (pixel >>> 8) & 255, blue = pixel & 255;
            luma[i] = (byte) ((77 * red + 150 * green + 29 * blue) >>> 8);
        }
        return luma;
    }

    @Override
    public void close() {
        if (latestFrame != null) {
            latestFrame.recycle();
        }
        latestFrame = null;
        if (ocr != null) {
            ocr.close();
        }
        closeDetector(detector);
        closeDetector(doorDetector);
    }

    private static void closeDetector(IndoorDetector detector) {
        if (detector == null) {
            return;
        }
        try {
            detector.close();
        } catch (Exception e) {
            Log.w("IndoorLens", "Could not close detector", e);
        }
    }
}
