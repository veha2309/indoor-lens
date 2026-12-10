package org.vicentric.indoorlens;

import android.Manifest;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.text.TextUtils;
import android.text.TextPaint;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.MotionEvent;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Space;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.EditText;
import android.widget.ImageView;
import androidx.activity.ComponentActivity;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.Preview;
import androidx.camera.core.UseCaseGroup;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;

public final class MainActivity extends ComponentActivity {

    private static final int BG = 0xff101917, CARD = 0xff1c2b26, MINT = 0xffa7f0cc;
    private static final int INK = 0xfff3faf6, MUTED = 0xffb5c8bf, AMBER = 0xffffdc99;
    private static final long RESULT_TIMEOUT_MS = 5500;
    private static final long FIND_TIMEOUT_MS = 4000;
    private static final long SIGN_TIMEOUT_MS = 5500;
    private final java.util.concurrent.ExecutorService worker = Executors.newSingleThreadExecutor();
    private final java.util.concurrent.ExecutorService previewWorker = Executors.newSingleThreadExecutor();
    private PreviewMotion previewMotion;
    private PreviewMotion.Sample sceneMotion;
    private final DoorIdentities doorIdentities = new DoorIdentities();
    private List<Findings.NumberedDoor> spokenDoors = Collections.emptyList();
    private ScanSession scanSession;
    private Button shareLogs;

    private record ScanSession(long startedAt, SessionLog log) {

        void add(String event) {
            log.add(SystemClock.elapsedRealtime() - startedAt, event);
        }
    }

    private enum DoorAction {
        FIND_DOOR("find_door"),
        READ_SIGN("read_sign"),
        MEASURE_DISTANCE("distance");
        final String id;

        DoorAction(String id) {
            this.id = id;
        }
    }

    private record DoorRequest(DoorAction kind, long startedAt, long deadline) {

        boolean sign() {
            return kind == DoorAction.READ_SIGN;
        }

        boolean distance() {
            return kind == DoorAction.MEASURE_DISTANCE;
        }

        String action() {
            return kind.id;
        }
    }

    private record DoorSpeech(String id, DoorRequest command, ScanSession session) {}
    private volatile DoorRequest doorRequest;
    private volatile DoorSpeech doorSpeech;
    // Owned by the analysis worker.
    private DoorRequest analyzedRequest;
    private int requestFrames;
    private long lastSearchFallback;
    private boolean signProcessed;
    private DoorSearch.Candidate searchCandidate;
    private String doorResponse = "";
    private final Runnable doorTimeout = this::onDoorTimeout;
    private volatile int generation;
    private volatile CameraScanner scanner; // only the analysis worker mutates it
    private DoorLibrary doorLibrary; // accessed only by worker
    private boolean requested, active, speechReady;
    private TextToSpeech speech;
    private PreviewView preview;
    private ScannerOverlay overlay;
    private TextView badge, headline, objects, text;
    private Button camera, read, findDoor, readSign, howFar;
    private ProcessCameraProvider provider;
    private ImageAnalysis analysis;
    private Findings.Scene scene;
    private long sceneCapturedAt;
    private long displayedAt;
    private long distanceRequestedAt;
    private volatile float uprightFocalPx;
    private volatile int uprightImageHeight;
    private boolean wasCenteredDoor;
    private long lastHapticCenteredAt;
    private long lastHapticSeenAt;
    private final Runnable expire = () -> {
        if (active && scene != null) {
            showWaiting("Waiting for a fresh scan…");
        }
    };
    private final androidx.activity.result.ActivityResultLauncher<String> permission = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) {
                    requested = true;
                    startCamera();
                } else {
                    requested = false;
                    showWaiting("Allow camera access to start scanning.");
                    camera.setText("Allow camera");
                }
            });
    private final androidx.activity.result.ActivityResultLauncher<Intent> distance = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                var data = result.getData();
                if (result.getResultCode() != RESULT_OK || data == null) {
                    if (scanSession != null) {
                        scanSession.add("door_action=distance outcome=cancelled");
                    }
                    return;
                }
                var response = data.getStringExtra(DistanceActivity.RESPONSE);
                if (response == null) {
                    return;
                }
                doorResponse = response;
                showDoorStatus();
                if (!speak(response, "door_distance")) {
                    Toast.makeText(this, response, Toast.LENGTH_LONG).show();
                }
                if (scanSession != null) {
                    var trace = data.getStringArrayExtra(DistanceActivity.TRACE);
                    if (trace != null) {
                        for (var entry : trace) {
                            scanSession.add("distance_trace " + entry);
                        }
                    }
                    scanSession.add("door_action=distance outcome="
                            + data.getStringExtra(DistanceActivity.OUTCOME)
                            + " response_ms=" + (SystemClock.elapsedRealtime() - distanceRequestedAt)
                            + " distance_mm=" + data.getIntExtra(DistanceActivity.MILLIMETERS, 0)
                            + " tracking=" + data.getBooleanExtra("tracking", false)
                            + " depth=" + data.getBooleanExtra("depth", false)
                            + " " + data.getStringExtra(DistanceActivity.DIAGNOSTICS));
                }
            });

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        requested = state != null ? state.getBoolean("scan") : hasCamera();
        if (state != null) {
            distanceRequestedAt = state.getLong("distance_requested");
        }
        buildScreen();
        speech = new TextToSpeech(this, status -> runOnUiThread(() -> {
            if (isDestroyed() || status != TextToSpeech.SUCCESS || speech == null) {
                return;
            }
            // Avoid selecting a voice that requires sending observed text to a network service.
            var voices = speech.getVoices();
            if (voices == null) {
                return;
            }
            var offline = voices.stream().filter(v -> !v.isNetworkConnectionRequired()
                    && v.getLocale().getLanguage().equals("en")
                    && !v.getFeatures().contains("notInstalled")).min(
                    java.util.Comparator.comparingInt(v -> v.getLocale().equals(Locale.ENGLISH)
                            || v.getLocale().equals(Locale.getDefault()) ? 0 : 1));
            speechReady = offline.isPresent() && speech.setVoice(offline.get()) == TextToSpeech.SUCCESS;
        }));
        speech.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override
            public void onStart(String id) {
                var event = doorSpeech;
                if (event != null && event.id().equals(id)) {
                    event.session().add("door_action=" + event.command().action() + " stage=speech_started"
                            + " speech_start_ms=" + (SystemClock.elapsedRealtime() - event.command().startedAt()));
                }
            }

            @Override
            public void onDone(String id) {
            }

            @Override
            public void onError(String id) {
            }
        });
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        out.putBoolean("scan", requested);
        out.putLong("distance_requested", distanceRequestedAt);
        super.onSaveInstanceState(out);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (requested && hasCamera()) {
            startCamera();
        }
    }

    @Override
    protected void onPause() {
        stopCamera();
        if (speech != null) {
            speech.stop();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        worker.execute(() -> {
            if (doorLibrary != null) {
                doorLibrary.close();

            }
        });
        worker.shutdown();
        previewWorker.shutdown();
        if (speech != null) {
            speech.shutdown();
        }
        super.onDestroy();
    }

    private boolean hasCamera() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void toggleCamera() {
        if (active) {
            requested = false;
            stopCamera();
            return;
        }
        if (!hasCamera()) {
            if (getPreferences(MODE_PRIVATE).getBoolean("asked", false)
                    && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                requested = true;
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null)));
            } else {
                getPreferences(MODE_PRIVATE).edit().putBoolean("asked", true).apply();
                permission.launch(Manifest.permission.CAMERA);
            }
            return;
        }
        requested = true;
        scanSession = null;
        startCamera();
    }

    private void startCamera() {
        if (active || isDestroyed()) {
            return;
        }
        if (scanSession == null) {
            scanSession = new ScanSession(SystemClock.elapsedRealtime(), new SessionLog());
            scanSession.add("session_started mode=camera device=" + android.os.Build.MODEL
                    + " android_api=" + android.os.Build.VERSION.SDK_INT);
        }
        var diagnostics = scanSession;
        diagnostics.add("camera_started");
        shareLogs.setEnabled(true);
        active = true;
        int token = ++generation;
        badge.setText("●  LIVE");
        badge.setTextColor(MINT);
        camera.setText("Pause camera");
        showWaiting("Looking for doors and objects…");
        preview.post(() -> {
            if (generation != token) {
                return;
            }
            var future = ProcessCameraProvider.getInstance(this);
            future.addListener(() -> {
                if (generation != token) {
                    return;
                }
                try {
                    provider = future.get();
                    var viewport = preview.getViewPort();
                    if (viewport == null) {
                        throw new IllegalStateException("Preview is not ready");
                    }
                    int rotation = preview.getDisplay().getRotation();
                    var previewCase = new Preview.Builder().setTargetRotation(rotation).build();
                    previewCase.setSurfaceProvider(preview.getSurfaceProvider());
                    analysis = new ImageAnalysis.Builder().setTargetRotation(rotation)
                            .setResolutionSelector(new androidx.camera.core.resolutionselector.ResolutionSelector.Builder()
                                    .setResolutionStrategy(new androidx.camera.core.resolutionselector.ResolutionStrategy(
                                            new android.util.Size(1280, 720),
                                            androidx.camera.core.resolutionselector.ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                                    .build())
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build();
                    var motion = new PreviewMotion();
                    previewMotion = motion;
                    var analyzing = new java.util.concurrent.atomic.AtomicBoolean();
                    var boundCamera = new androidx.camera.core.Camera[1];
                    analysis.setAnalyzer(previewWorker, image -> {
                        try {
                            if (token != generation) {
                                return;
                            }
                            long capturedAt = SystemClock.elapsedRealtime();
                            var existing = scanner;
                            var command = doorRequest;
                            boolean focused = command != null && capturedAt <= command.deadline();
                            boolean scan = (focused || existing == null || existing.ready(capturedAt))
                                    && analyzing.compareAndSet(false, true);
                            try {
                                motion.observe(image, scan);
                            } catch (RuntimeException | LinkageError failure) {
                                motion.disable();
                                android.util.Log.w("IndoorLens", "Preview motion unavailable", failure);
                                diagnostics.add("motion_error=" + failure.getClass().getSimpleName());
                            }
                            overlay.postInvalidateOnAnimation();
                            if (!scan) {
                                return;
                            }
                            var cam = boundCamera[0];
                            if (cam != null && uprightFocalPx <= 0) {
                                uprightFocalPx = resolveUprightFocalPx(cam.getCameraInfo(),
                                        image.getWidth(), image.getHeight(), image.getImageInfo().getRotationDegrees());
                            }
                            var capturedMotion = motion.latest();
                            Bitmap bitmap = CameraScanner.snapshot(image);
                            uprightImageHeight = bitmap.getHeight();
                            try {
                                worker.execute(() -> {
                                    boolean handedOff = false;
                                    try {
                                        if (token != generation) {
                                            return;
                                        }
                                        if (doorLibrary == null) {
                                            doorLibrary = new DoorLibrary(this);
                                        }
                                        if (scanner == null) {
                                            scanner = new CameraScanner(this, doorLibrary, diagnostics::add);
                                        }
                                        handedOff = true;
                                        boolean focusThisFrame = focused && doorRequest == command;
                                        if (focusThisFrame && analyzedRequest != command) {
                                            analyzedRequest = command;
                                            requestFrames = 0;
                                            lastSearchFallback = 0;
                                            signProcessed = false;
                                        }
                                        boolean fallbackDoor = focusThisFrame && ++requestFrames >= 2
                                                && (lastSearchFallback == 0 || capturedAt - lastSearchFallback >= 1250)
                                                && capturedAt + 850 < command.deadline();
                                        if (fallbackDoor) {
                                            lastSearchFallback = capturedAt;
                                        }
                                        scanner.analyze(bitmap, capturedAt, motion, capturedMotion,
                                                focusThisFrame, fallbackDoor,
                                                () -> focusThisFrame && command.sign() && !signProcessed && doorRequest == command
                                                && SystemClock.elapsedRealtime() <= command.deadline(),
                                                (result, labelsPending) -> runOnUiThread(() -> {
                                                    if (token != generation || (focusThisFrame && doorRequest != command)) {
                                                        return;
                                                    }
                                                    render(result, labelsPending, focusThisFrame, capturedMotion, capturedAt);
                                                    if (focusThisFrame && doorRequest == command && !command.sign()) {
                                                        if (command.distance()) {
                                                            replyIfDistanceFound(command);
                                                        } else {
                                                            replyIfDoorFound(command);
                                                        }
                                                    }
                                                }), sign -> {
                                                    signProcessed = true;
                                                    runOnUiThread(() -> {
                                                        if (token == generation && doorRequest == command) {
                                                            if (sign.isEmpty()) {
                                                                finishDoorRequest(command, "unreadable",
                                                                        "Couldn't read the door sign. Try moving closer and aiming at the sign.");
                                                            } else {
                                                                finishDoorRequest(command, "text", "Text near the door reads " + sign + ".");
                                                            }
                                                        }
                                                    });
                                                });
                                    } catch (Exception failure) {
                                        diagnostics.add("scan_error=" + failure.getClass().getSimpleName());
                                        reportScanFailure(token, failure);
                                    } finally {
                                        if (!handedOff) {
                                            bitmap.recycle();
                                        }
                                        analyzing.set(false);
                                    }
                                });
                            } catch (java.util.concurrent.RejectedExecutionException closing) {
                                bitmap.recycle();
                                analyzing.set(false);
                            }
                        } catch (Exception failure) {
                            analyzing.set(false);
                            diagnostics.add("frame_error=" + failure.getClass().getSimpleName());
                            reportScanFailure(token, failure);
                        } finally {
                            image.close();
                        }
                    });
                    boundCamera[0] = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, new UseCaseGroup.Builder()
                            .setViewPort(viewport).addUseCase(previewCase).addUseCase(analysis).build());
                } catch (Exception e) {
                    android.util.Log.e("IndoorLens", "Camera could not start", e);
                    diagnostics.add("camera_start_error=" + e.getClass().getSimpleName());
                    cameraError("Camera unavailable. Try again.");
                }
            }, getMainExecutorCompat());
        });
    }

    private java.util.concurrent.Executor getMainExecutorCompat() {
        return androidx.core.content.ContextCompat.getMainExecutor(this);
    }

    private void reportScanFailure(int token, Exception failure) {
        android.util.Log.e("IndoorLens", "Camera analysis failed", failure);
        runOnUiThread(() -> {
            if (token == generation) {
                cameraError("Scan failed. Try starting the camera again.");
            }
        });
    }

    private void cameraError(String message) {
        requested = false;
        stopCamera();
        showWaiting(message);
    }

    private void stopCamera() {
        doorRequest = null;
        recentDoorHeights.clear();
        lastDoorHeightAt = 0;
        doorResponse = "";
        if (doorSpeech != null && speech != null) {
            speech.stop();
        }
        doorSpeech = null;
        overlay.removeCallbacks(doorTimeout);
        if (active) {
            if (scanSession != null) {
                scanSession.add("camera_paused");
            }
            ++generation;
            active = false;
            if (analysis != null) {
                analysis.clearAnalyzer();
            }
            var motion = previewMotion;
            previewMotion = null;
            doorIdentities.reset();
            if (motion != null) {
                previewWorker.execute(motion::close);
            }
            if (provider != null) {
                provider.unbindAll();
            }
            analysis = null;
            provider = null;
            worker.execute(() -> {
                if (scanner != null) {
                    scanner.close();
                }
                scanner = null;
            });
        }
        badge.setText("○  PAUSED");
        badge.setTextColor(MUTED);
        camera.setText(hasCamera() ? "Start camera" : "Allow camera");
        showWaiting("Point the camera at a doorway or sign.");
    }

    private void showWaiting(String message) {
        scene = null;
        sceneMotion = null;
        spokenDoors = Collections.emptyList();
        overlay.removeCallbacks(expire);
        overlay.update(null, Collections.emptyList(), Collections.emptySet());
        headline.setText(active ? "Scanning" : "Ready to scan");
        objects.setText(message);
        showDoorStatus();
        read.setEnabled(active);
        findDoor.setEnabled(active);
        readSign.setEnabled(active);
        howFar.setEnabled(active);
    }

    private void render(Findings.Scene result, boolean labelsPending, boolean focused,
            PreviewMotion.Sample capturedMotion, long capturedAt) {
        scene = result;
        sceneCapturedAt = capturedAt;
        sceneMotion = capturedMotion;
        displayedAt = SystemClock.elapsedRealtime();
        var near = Findings.nearbyText(result);
        var motion = previewMotion;
        var numberedDoors = doorIdentities.update(result, near, capturedAt, !labelsPending && !focused, capturedMotion,
                (box, from, to) -> from.equals(to) ? box : motion == null ? null : motion.projectTracked(box, from, to),
                (box, from, to) -> motion == null ? null : motion.projectForReacquisition(box, from, to));
        spokenDoors = numberedDoors;
        if (!labelsPending && scanSession != null) {
            var projected = motion == null ? capturedMotion : motion.latest();
            var doorNumbers = new ArrayList<Integer>();
            long confirmedSigns = 0;
            for (var door : numberedDoors) {
                if (door.number() > 0) {
                    doorNumbers.add(door.number());
                }
                if (!door.sign().isEmpty()) {
                    confirmedSigns++;
                }
            }
            scanSession.add("scan=" + capturedAt + " shown=" + result.objects().size()
                    + " held=" + result.objects().stream().filter(Findings.ObjectHit::held).count()
                    + " tentative=" + result.objects().stream().filter(Findings.ObjectHit::tentative).count()
                    + " door_numbers=" + doorNumbers + " confirmed_signs=" + confirmedSigns
                    + " unnumbered_doors=" + (numberedDoors.size() - doorNumbers.size())
                    + " motion_segment=" + capturedMotion.segment()
                    + " preview_steps=" + (projected.sequence() - capturedMotion.sequence())
                    + " motion_continuous=" + (projected.segment() == capturedMotion.segment()));
        }
        overlay.update(result, numberedDoors, near.keySet());
        var centered = centeredForDistance(DoorSearch.visibleDoors(spokenDoors, overlay::visibleBox, false));
        if (centered != null && !DoorDistance.isClippedVertically(centered.door().hit().box())) {
            recordDoorHeight(centered.door().hit().box().height(), capturedAt);
        }
        updateAimingHaptics(centered != null, capturedAt);
        overlay.removeCallbacks(expire);
        overlay.postDelayed(expire, RESULT_TIMEOUT_MS);
        long doors = numberedDoors.stream().filter(door -> !door.hit().held() && !door.hit().tentative()).count();
        long possibleDoors = numberedDoors.stream().filter(door -> !door.hit().held() && door.hit().tentative()).count();
        long heldDoors = numberedDoors.stream().filter(door -> door.hit().held()).count();
        var labels = Findings.otherObjectCounts(result);
        String possibleLabel = possibleDoors == 1 ? "Possible door" : possibleDoors + " possible doors";
        if (doors > 0 && possibleDoors > 0) {
            labels.add(0, possibleLabel);
        }
        boolean empty = doors == 0 && possibleDoors == 0 && heldDoors == 0 && labels.isEmpty();
        headline.setText(doors > 0 ? (doors == 1 ? "Door detected" : doors + " doors detected")
                : possibleDoors > 0 ? possibleLabel
                        : heldDoors > 0 ? (heldDoors == 1 ? "Door last seen" : "Doors last seen")
                                : !result.objectsOk() ? "Object scan unavailable"
                                : empty ? (result.text().isEmpty() ? "No objects detected" : "Text detected")
                                        : "Objects detected");
        objects.setText(labels.isEmpty() ? (empty ? "Aim steadily and include the whole doorway." : "Tap a door to save a label or add an angle.")
                : String.join("  ·  ", labels));
    }

    private void speak() {
        doorSpeech = null;
        String summary = scanSummary();
        if (!speak(summary, "scan")) {
            Toast.makeText(this, summary, Toast.LENGTH_LONG).show();
        }
    }

    private boolean speak(String summary, String utteranceId) {
        if (!speechReady) {
            return false;
        }
        return speech.speak(summary, TextToSpeech.QUEUE_FLUSH, null, utteranceId) == TextToSpeech.SUCCESS;
    }

    private void requestDoor(boolean sign) {
        if (!active || doorRequest != null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        var command = new DoorRequest(sign ? DoorAction.READ_SIGN : DoorAction.FIND_DOOR,
                now, now + (sign ? SIGN_TIMEOUT_MS : FIND_TIMEOUT_MS));
        doorResponse = "";
        searchCandidate = null;
        doorRequest = command;
        if (scanSession != null) {
            scanSession.add("door_action=" + command.action() + " stage=requested");
        }
        showDoorStatus();
        overlay.postDelayed(doorTimeout, command.deadline() - now);
    }

    private void requestDistance() {
        if (!active || doorRequest != null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        var command = new DoorRequest(DoorAction.MEASURE_DISTANCE, now, now + FIND_TIMEOUT_MS);
        doorResponse = "";
        searchCandidate = null;
        doorRequest = command;
        if (scanSession != null) {
            scanSession.add("door_action=distance stage=requested");
        }
        if (scene != null && now - sceneCapturedAt <= 1500) {
            var confirmed = DoorSearch.visibleDoors(spokenDoors, overlay::visibleBox, false);
            var target = centeredForDistance(confirmed);
            if (target != null) {
                if (DoorDistance.isClippedVertically(target.door().hit().box())) {
                    finishDoorRequest(command, "clipped", "Step back slightly so the whole door is in view.");
                    return;
                }
                float meters = estimateDoorDistance(target);
                if (Float.isFinite(meters)) {
                    finishDistanceRequest(command, "measured_cached", meters, target);
                    return;
                }
            }
        }
        showDoorStatus();
        overlay.postDelayed(doorTimeout, command.deadline() - now);
    }

    private void replyIfDistanceFound(DoorRequest command) {
        if (scene == null || sceneCapturedAt < command.startedAt()) {
            return;
        }
        var confirmed = DoorSearch.visibleDoors(spokenDoors, overlay::visibleBox, false);
        var target = centeredForDistance(confirmed);
        if (target != null) {
            if (DoorDistance.isClippedVertically(target.door().hit().box())) {
                finishDoorRequest(command, "clipped", "Step back slightly so the whole door is in view.");
                return;
            }
            recordDoorHeight(target.door().hit().box().height(), sceneCapturedAt);
            if (recentDoorHeights.size() >= DISTANCE_HEIGHT_MIN_SAMPLES) {
                float meters = estimateDoorDistance(target);
                if (Float.isFinite(meters)) {
                    finishDistanceRequest(command, "measured", meters, target);
                    return;
                }
            }
            return;
        }
        var visible = DoorSearch.visibleDoors(spokenDoors, overlay::visibleBox, true);
        var candidate = centeredForDistance(visible);
        var motion = previewMotion;
        searchCandidate = DoorSearch.Candidate.observe(searchCandidate, candidate == null ? null : candidate.door(),
                sceneMotion, sceneCapturedAt, (box, from, to) -> motion == null ? null : motion.project(box, from, to));
        if (candidate != null && searchCandidate.repeated() && sceneCapturedAt - command.startedAt() >= 1000) {
            if (DoorDistance.isClippedVertically(candidate.door().hit().box())) {
                finishDoorRequest(command, "clipped", "Step back slightly so the whole door is in view.");
                return;
            }
            float meters = estimateDoorDistance(candidate);
            if (Float.isFinite(meters)) {
                finishDistanceRequest(command, "measured_possible", meters, candidate);
            }
        }
    }
    private static final int DISTANCE_HEIGHT_WINDOW = 5;
    private static final int DISTANCE_HEIGHT_MIN_SAMPLES = 3;
    private static final long DISTANCE_HEIGHT_STALE_MS = 1500;
    private final java.util.ArrayDeque<Float> recentDoorHeights = new java.util.ArrayDeque<>(DISTANCE_HEIGHT_WINDOW);
    private long lastDoorHeightAt;

    private void recordDoorHeight(float height, long capturedAt) {
        if (capturedAt == lastDoorHeightAt) {
            return;
        }
        if (capturedAt - lastDoorHeightAt > DISTANCE_HEIGHT_STALE_MS) {
            recentDoorHeights.clear();
        }
        lastDoorHeightAt = capturedAt;
        if (recentDoorHeights.size() == DISTANCE_HEIGHT_WINDOW) {
            recentDoorHeights.removeFirst();
        }
        recentDoorHeights.addLast(height);
    }

    private float medianDoorHeight(float fallbackHeight) {
        int count = recentDoorHeights.size();
        if (count == 0) {
            return fallbackHeight;
        }
        float[] sorted = new float[count];
        int i = 0;
        for (float h : recentDoorHeights) {
            sorted[i++] = h;
        }
        java.util.Arrays.sort(sorted);
        return (count & 1) == 1
                ? sorted[count / 2]
                : (sorted[count / 2 - 1] + sorted[count / 2]) * 0.5f;
    }

    private static DoorSearch.VisibleDoor centeredForDistance(List<DoorSearch.VisibleDoor> visible) {
        for (var door : visible) {
            var box = door.box();
            if (box.height() >= .20f && box.left() <= .60f && box.right() >= .40f) {
                return door;
            }
        }
        return null;
    }

    // private float recordAndMedianDoorHeight(float height, long now) {
    //     if (now - lastDoorHeightAt > DISTANCE_HEIGHT_STALE_MS) {
    //         recentDoorHeights.clear();
    //     }
    //     lastDoorHeightAt = now;
    //     if (recentDoorHeights.size() == DISTANCE_HEIGHT_WINDOW) {
    //         recentDoorHeights.removeFirst();
    //     }
    //     recentDoorHeights.addLast(height);
    //     int count = recentDoorHeights.size();
    //     float[] sorted = new float[count];
    //     int i = 0;
    //     for (float h : recentDoorHeights) {
    //         sorted[i++] = h;
    //     }
    //     java.util.Arrays.sort(sorted);
    //     return (count & 1) == 1
    //             ? sorted[count / 2]
    //             : (sorted[count / 2 - 1] + sorted[count / 2]) * 0.5f;
    // }
    private float estimateDoorDistance(DoorSearch.VisibleDoor target) {
        var box = target.door().hit().box();
        recordDoorHeight(box.height(), sceneCapturedAt);
        float medianHeight = medianDoorHeight(box.height());
        float midY = (box.top() + box.bottom()) * 0.5f;
        float halfH = medianHeight * 0.5f;
        var smoothed = new Findings.Box(box.left(), midY - halfH, box.right(), midY + halfH);
        return DoorDistance.estimateFromUprightHeight(
                smoothed, uprightImageHeight, uprightFocalPx, DoorDistance.DEFAULT_DOOR_HEIGHT_METERS);
    }

    private void finishDistanceRequest(DoorRequest command, String outcome, float meters, DoorSearch.VisibleDoor target) {
        recentDoorHeights.clear();
        pulseHaptic(55, 220);
        if (scanSession != null) {
            var b = target.door().hit().box();
            scanSession.add(String.format(Locale.ROOT,
                    "door_action=distance detail focal=%.1f img_h=%d box=[%.3f,%.3f,%.3f,%.3f] score=%.3f distance_mm=%d",
                    uprightFocalPx, uprightImageHeight, b.left(), b.top(), b.right(), b.bottom(),
                    target.door().hit().score(), Math.round(meters * 1000)));
        }
        var numbered = target.door();
        String label = !numbered.savedName().isEmpty() ? numbered.savedName()
                : !numbered.sign().isEmpty() ? "Door " + numbered.sign()
                : numbered.hit().tentative() ? "Possible door" : "Door";
        finishDoorRequest(command, outcome, DoorDistance.response(label, Findings.direction(target.box()), meters));
    }

    private void updateAimingHaptics(boolean hasCenteredDoor, long now) {
        if (hasCenteredDoor) {
            if (!wasCenteredDoor || (doorRequest != null && now - lastHapticCenteredAt >= 1800)) {
                pulseHaptic(32, 160);
                lastHapticCenteredAt = now;
            }
            wasCenteredDoor = true;
            return;
        }
        wasCenteredDoor = false;
        if (doorRequest != null && now - lastHapticSeenAt >= 900) {
            var anyDoor = DoorSearch.visibleDoors(spokenDoors, overlay::visibleBox, true);
            if (!anyDoor.isEmpty()) {
                pulseHaptic(18, 70);
                lastHapticSeenAt = now;
            }
        }
    }

    private void pulseHaptic(int durationMs, int amplitude) {
        try {
            android.os.Vibrator vibrator;
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                var manager = getSystemService(android.os.VibratorManager.class);
                vibrator = manager == null ? null : manager.getDefaultVibrator();
            } else {
                vibrator = getSystemService(android.os.Vibrator.class);
            }
            if (vibrator == null || !vibrator.hasVibrator()) return;
            vibrator.vibrate(android.os.VibrationEffect.createOneShot(durationMs, amplitude));
        } catch (RuntimeException ignored) {
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, android.view.KeyEvent event) {
        if (active && event.getRepeatCount() == 0) {
            if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP) {
                if (doorRequest == null) requestDistance();
                return true;
            }
            if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) {
                speak();
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    @androidx.annotation.OptIn(markerClass = androidx.camera.camera2.interop.ExperimentalCamera2Interop.class)
    private float resolveUprightFocalPx(androidx.camera.core.CameraInfo info, int rawW, int rawH, int rotationDeg) {
        try {
            var camId = androidx.camera.camera2.interop.Camera2CameraInfo.from(info).getCameraId();
            var chars = getSystemService(android.hardware.camera2.CameraManager.class).getCameraCharacteristics(camId);
            boolean swapped = rotationDeg == 90 || rotationDeg == 270;
            int rawAxisPx = swapped ? rawW : rawH;
            float[] intrinsics = chars.get(android.hardware.camera2.CameraCharacteristics.LENS_INTRINSIC_CALIBRATION);
            var preArray = chars.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE);
            if (intrinsics != null && intrinsics.length >= 2 && preArray != null) {
                float f = swapped ? intrinsics[0] : intrinsics[1];
                int preAxis = swapped ? preArray.width() : preArray.height();
                if (f > 0 && preAxis > 0) {
                    return f * ((float) rawAxisPx / preAxis);
                }
            }
            float[] focals = chars.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            var physical = chars.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            if (focals != null && focals.length > 0 && physical != null) {
                float sensorMm = swapped ? physical.getWidth() : physical.getHeight();
                if (focals[0] > 0 && sensorMm > 0) {
                    return (focals[0] / sensorMm) * rawAxisPx;
                }
            }
        } catch (Exception e) {
            android.util.Log.w("IndoorLens", "Could not read camera focal length", e);
        }
        return 0f;
    }

    private void replyIfDoorFound(DoorRequest command) {
        if (scene == null || sceneCapturedAt < command.startedAt()) {
            return;
        }
        var confirmed = DoorSearch.visibleDoors(spokenDoors, overlay::visibleBox, false);
        if (!confirmed.isEmpty()) {
            finishDoorRequest(command, "confirmed", DoorSearch.describe(confirmed));
            return;
        }
        var visible = DoorSearch.visibleDoors(spokenDoors, overlay::visibleBox, true);
        var candidate = visible.isEmpty() ? null : visible.get(0);
        var motion = previewMotion;
        searchCandidate = DoorSearch.Candidate.observe(searchCandidate, candidate == null ? null : candidate.door(),
                sceneMotion, sceneCapturedAt, (box, from, to) -> motion == null ? null : motion.project(box, from, to));
        if (candidate != null && searchCandidate.repeated() && sceneCapturedAt - command.startedAt() >= 1450) {
            finishDoorRequest(command, "possible", DoorSearch.describe(List.of(candidate)));
        }
    }

    private void onDoorTimeout() {
        var command = doorRequest;
        if (command == null) {
            return;
        }
        if (command.sign()) {
            finishDoorRequest(command, "timeout", "Couldn't read the door sign. Center a door and try again.");
            return;
        }
        if (command.distance()) {
            var visible = sessionDoorCandidates(command);
            var target = centeredForDistance(visible);
            if (target != null) {
                if (DoorDistance.isClippedVertically(target.door().hit().box())) {
                    finishDoorRequest(command, "clipped", "Step back slightly so the whole door is in view.");
                    return;
                }
                float meters = estimateDoorDistance(target);
                if (Float.isFinite(meters)) {
                    finishDistanceRequest(command, "measured_timeout", meters, target);
                    return;
                }
            }
            finishDoorRequest(command, "no_door", "No clear door in the center. Aim at the door and try again.");
            return;
        }
        var visible = sessionDoorCandidates(command);
        if (visible.isEmpty()) {
            finishDoorRequest(command, "no_door", "No clear door yet. Try a slow sweep.");
        } else {
            finishDoorRequest(command, visible.get(0).door().hit().tentative() ? "possible" : "confirmed",
                    DoorSearch.describe(visible));
        }
    }

    private List<DoorSearch.VisibleDoor> sessionDoorCandidates(DoorRequest command) {
        if (scene == null || sceneCapturedAt < command.startedAt()
                || SystemClock.elapsedRealtime() - sceneCapturedAt > 2000) {
            return List.of();
        }
        return DoorSearch.visibleDoors(spokenDoors, overlay::visibleBox, true);
    }

    private void finishDoorRequest(DoorRequest command, String outcome, String response) {
        if (doorRequest != command) {
            return;
        }
        doorRequest = null;
        overlay.removeCallbacks(doorTimeout);
        doorResponse = response;
        showDoorStatus();
        String utteranceId = command.action() + "_" + command.startedAt();
        if (scanSession != null) {
            doorSpeech = new DoorSpeech(utteranceId, command, scanSession);
        }
        boolean queued = speak(response, utteranceId);
        if (!queued) {
            Toast.makeText(this, response, Toast.LENGTH_LONG).show();
        }
        if (scanSession != null) {
            scanSession.add("door_action=" + command.action() + " outcome=" + outcome
                    + " response_ms=" + (SystemClock.elapsedRealtime() - command.startedAt()) + " speech_queued=" + queued);
        }
    }

    private void showDoorStatus() {
        var command = doorRequest;
        text.setText(command != null
                ? (command.sign() ? "Center the door. Checking its sign…"
                : command.distance() ? "Center the door. Measuring distance…"
                : "Looking for a door…")
                : doorResponse.isEmpty() ? "Center a door to read its sign." : doorResponse);
        text.setTextColor(doorResponse.isEmpty() ? MUTED : AMBER);
    }

    private String scanSummary() {
        if (scene == null) {
            return active ? objects.getText().toString() : "Camera paused. " + objects.getText();
        }
        if (SystemClock.elapsedRealtime() - displayedAt > RESULT_TIMEOUT_MS) {
            return "Waiting for a fresh scan.";
        }
        return Findings.spokenObjects(scene, spokenDoors, overlay::visibleBox);
    }

    private void shareScanLogs() {
        if (scanSession == null) {
            return;
        }
        String report = "Indoor Lens camera scan diagnostics (up to 500 recent events)\n"
                + scanSession.log().snapshot();
        try {
            var folder = new java.io.File(getCacheDir(), "scan-logs");
            if (!folder.isDirectory() && !folder.mkdirs()) {
                throw new java.io.IOException("Cannot create log cache");
            }
            var file = java.io.File.createTempFile("indoor-lens-scan-", ".txt", folder);
            try (var output = new java.io.FileOutputStream(file)) {
                output.write(report.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            var uri = androidx.core.content.FileProvider.getUriForFile(this, getPackageName() + ".arlogs", file);
            var share = new Intent(Intent.ACTION_SEND).setType("text/plain");
            share.putExtra(Intent.EXTRA_STREAM, uri);
            share.setClipData(android.content.ClipData.newRawUri("Indoor Lens scan logs", uri));
            share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(share, "Share scan logs"));
        } catch (java.io.IOException | IllegalArgumentException | android.content.ActivityNotFoundException error) {
            android.util.Log.w("IndoorLens", "Could not share scan log", error);
            Toast.makeText(this, "Could not share the scan log.", Toast.LENGTH_SHORT).show();
        }
    }

    private void labelDoor(Findings.ObjectHit door) {
        if (!active || scene == null || SystemClock.elapsedRealtime() - displayedAt > 2500) {
            return;
        }
        int token = generation;
        worker.execute(() -> {
            Bitmap sample = null;
            try {
                if (scanner == null || token != generation) {
                    return;
                }
                sample = scanner.captureDoor(door);
                var labels = doorLibrary.labels();
                Bitmap snapshot = sample;
                runOnUiThread(() -> {
                    if (isDestroyed() || token != generation) {
                        snapshot.recycle();
                        return;
                    }
                    showLabelChoices(snapshot, labels);
                });
            } catch (Exception e) {
                if (sample != null) {
                    sample.recycle();
                }
                runOnUiThread(() -> Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    private void showLabelChoices(Bitmap sample, List<DoorLibrary.Label> labels) {
        var choices = new ArrayList<String>();
        choices.add("Create a new door label");
        for (var label : labels) {
            choices.add(label.name() + " · " + label.samples() + " samples");
        }
        var selection = new AlertDialog.Builder(this).setTitle("Save this door")
                .setItems(choices.toArray(new String[0]), (dialog, index)
                        -> showSampleDialog(sample.copy(Bitmap.Config.ARGB_8888, false), index == 0 ? null : labels.get(index - 1)))
                .setNegativeButton("Cancel", null).create();
        selection.setOnDismissListener(dialog -> sample.recycle());
        selection.show();
    }

    private void showSampleDialog(Bitmap sample, DoorLibrary.Label existing) {
        var content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(8), dp(20), dp(8));
        var photo = new ImageView(this);
        photo.setImageBitmap(sample);
        photo.setAdjustViewBounds(true);
        photo.setMaxHeight(dp(220));
        content.addView(photo);
        var name = new EditText(this);
        name.setSingleLine(true);
        name.setHint("Cabin 1 door");
        name.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(80)});
        if (existing == null) {
            content.addView(name);
        }
        var help = new TextView(this);
        help.setText("Check the selected door. Add another angle by tapping the door again.");
        content.addView(help);
        var dialog = new AlertDialog.Builder(this)
                .setTitle(existing == null ? "Name this door" : "Add angle · " + existing.name())
                .setView(content).setPositiveButton("Save sample", null).setNegativeButton("Cancel", null).create();
        dialog.setOnDismissListener(d -> {
            photo.setImageDrawable(null);
            sample.recycle();
        });
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String label = existing == null ? name.getText().toString().trim() : existing.name();
            if (label.isEmpty()) {
                name.setError("Enter a door name");
                return;
            }
            Bitmap copy = sample.copy(Bitmap.Config.ARGB_8888, false);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
            dialog.setCancelable(false);
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
            worker.execute(() -> {
                String error = null;
                try {
                    doorLibrary.save(copy, existing == null ? null : existing.id(), label);
                    if (scanner != null) {
                        scanner.samplesChanged();
                    }
                } catch (Exception e) {
                    error = e.getMessage();
                } finally {
                    copy.recycle();
                }
                String failure = error;
                runOnUiThread(() -> {
                    if (isDestroyed()) {
                        return;
                    }
                    if (failure == null) {
                        dialog.dismiss();
                        Toast.makeText(this, "Sample saved for " + label, Toast.LENGTH_SHORT).show();
                    } else {
                        help.setText(failure);
                        dialog.setCancelable(true);
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(true);
                    }
                });
            });
        }));
        dialog.show();
    }

    private void buildScreen() {
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        var root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(10), dp(6), dp(10), dp(8));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (android.os.Build.VERSION.SDK_INT >= 35) {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(dp(10) + bars.left, dp(6) + bars.top, dp(10) + bars.right, dp(8) + bars.bottom);
            }
            return insets;
        });
        setContentView(root);
        var header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        var title = label("Indoor Lens", 23, INK, true);
        ViewCompat.setAccessibilityHeading(title, true);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        badge = label("○  PAUSED", 11, MUTED, true);
        badge.setPadding(dp(10), dp(6), dp(10), dp(6));
        badge.setBackground(surface(CARD, 20));
        badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        header.addView(badge);
        shareLogs = button("Share scan logs", CARD, MINT);
        shareLogs.setTextSize(12);
        shareLogs.setOnClickListener(v -> shareScanLogs());
        shareLogs.setEnabled(false);
        header.addView(shareLogs);
        root.addView(header);
        gap(root, 7);

        var viewport = new FrameLayout(this);
        viewport.setBackground(surface(0xff080e0c, 10));
        viewport.setClipToOutline(true);
        viewport.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        preview = new PreviewView(this);
        preview.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        preview.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        viewport.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        overlay = new ScannerOverlay();
        viewport.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        root.addView(viewport, new LinearLayout.LayoutParams(-1, 0, 1));

        gap(root, 7);
        var card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(10), dp(5), dp(10), dp(5));
        card.setBackground(surface(CARD, 10));
        card.setFocusable(true);
        ViewCompat.setScreenReaderFocusable(card, true);
        card.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        // Build the summary on request so camera updates don't push repeated speech.
        ViewCompat.setAccessibilityDelegate(card, new AccessibilityDelegateCompat() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfoCompat info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                String status = doorRequest != null || !doorResponse.isEmpty() ? text.getText().toString() + " " : "";
                info.setContentDescription(status + scanSummary());
            }
        });
        headline = label("", 18, INK, true);
        objects = label("", 13, MUTED, false);
        text = label("", 13, AMBER, false);
        headline.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        objects.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        text.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        // Reserve result space so the camera viewport and overlay stay aligned as text changes.
        headline.setSingleLine(true);
        headline.setEllipsize(TextUtils.TruncateAt.END);
        objects.setLines(2);
        text.setLines(2);
        objects.setEllipsize(TextUtils.TruncateAt.END);
        text.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(headline);
        card.addView(objects);
        card.addView(text);
        root.addView(card);
        gap(root, 8);

        var controls = new LinearLayout(this);
        camera = button(hasCamera() ? "Start camera" : "Allow camera", CARD, INK);
        read = button("Read results aloud", MINT, BG);
        read.setContentDescription("Read results aloud. Shortcut: Volume Down");
        controls.addView(camera, new LinearLayout.LayoutParams(0, -2, 1));
        controls.addView(new Space(this), new LinearLayout.LayoutParams(dp(8), 1));
        controls.addView(read, new LinearLayout.LayoutParams(0, -2, 1));
        camera.setOnClickListener(v -> toggleCamera());
        read.setOnClickListener(v -> speak());
        root.addView(controls);
        var doorControls = new LinearLayout(this);
        findDoor = button("Find a door", MINT, BG);
        readSign = button("Read door sign", CARD, INK);
        howFar = button("How far?", CARD, INK);
        howFar.setContentDescription("How far is the door? Shortcut: Volume Up");
        doorControls.addView(findDoor, new LinearLayout.LayoutParams(0, -2, 1));
        doorControls.addView(new Space(this), new LinearLayout.LayoutParams(dp(8), 1));
        doorControls.addView(readSign, new LinearLayout.LayoutParams(0, -2, 1));
        doorControls.addView(new Space(this), new LinearLayout.LayoutParams(dp(8), 1));
        doorControls.addView(howFar, new LinearLayout.LayoutParams(0, -2, 1));
        findDoor.setOnClickListener(v -> requestDoor(false));
        readSign.setOnClickListener(v -> requestDoor(true));
        howFar.setOnClickListener(v -> requestDistance());
        root.addView(doorControls);
        showWaiting("Point the camera at a doorway or sign.");
    }

    private Button button(String value, int bg, int fg) {
        var button = new Button(this);
        button.setAllCaps(false);
        button.setText(value);
        button.setTextSize(14);
        button.setTextColor(new android.content.res.ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[0]}, new int[]{0xff52695e, fg}));
        button.setMinHeight(dp(48));
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x336d9a84), surface(bg, 14), null));
        return button;
    }

    private GradientDrawable surface(int color, int radius) {
        var background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        return background;
    }

    private TextView label(String value, int size, int color, boolean bold) {
        var label = new TextView(this);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        if (bold) {
            label.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        }
        return label;
    }

    private void gap(LinearLayout root, int height) {
        root.addView(new Space(this), new LinearLayout.LayoutParams(1, dp(height)));
    }

    private int dp(float n) {
        return Math.round(n * getResources().getDisplayMetrics().density);
    }

    private final class ScannerOverlay extends View {

        private final TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private Findings.Scene result;
        private List<Findings.NumberedDoor> numberedDoors;
        private Set<Findings.ObjectHit> shownDoors;
        private Set<Findings.TextHit> signs;
        private final java.util.Map<RectF, Findings.ObjectHit> tapTargets = new java.util.LinkedHashMap<>();

        ScannerOverlay() {
            super(MainActivity.this);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        }

        void update(Findings.Scene scene, List<Findings.NumberedDoor> doors, Set<Findings.TextHit> matchedSigns) {
            result = scene;
            numberedDoors = doors;
            shownDoors = new java.util.HashSet<>();
            for (var door : doors) {
                shownDoors.add(door.hit());
            }
            signs = matchedSigns;
            invalidate();
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (event.getAction() == MotionEvent.ACTION_DOWN) {
                return true;
            }
            if (event.getAction() != MotionEvent.ACTION_UP) {
                return true;
            }
            performClick();
            for (var target : tapTargets.entrySet()) {
                if (target.getKey().contains(event.getX(), event.getY())) {
                    labelDoor(target.getValue());
                    return true;
                }
            }
            if (numberedDoors == null) {
                return true;
            }
            var candidates = new ArrayList<Findings.ObjectHit>();
            for (var door : numberedDoors) {
                var b = visibleBox(door.hit());
                if (b == null) {
                    continue;
                }
                if (!door.hit().held() && new RectF(b.left() * getWidth(), b.top() * getHeight(),
                        b.right() * getWidth(), b.bottom() * getHeight()).contains(event.getX(), event.getY())) {
                    candidates.add(door.hit());
                }
            }
            if (candidates.size() == 1) {
                labelDoor(candidates.get(0));
            }
            return true;
        }

        @Override
        public boolean performClick() {
            super.performClick();
            return true;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            tapTargets.clear();
            float w = getWidth(), h = getHeight();
            paint.setColor(0xaab5c8bf);
            paint.setStrokeWidth(dp(1));
            float x = w / 2, y = h / 2, r = dp(5);
            if (result == null || result.objects().isEmpty()) {
                canvas.drawLine(x - r, y, x + r, y, paint);
                canvas.drawLine(x, y - r, x, y + r, paint);
            }
            if (result == null) {
                return;
            }
            for (var hit : result.objects()) {
                if (hit.isDoor() && !shownDoors.contains(hit)) {
                    continue;
                }
                var box = visibleBox(hit);
                if (box == null) {
                    continue;
                }
                float left = box.left() * w, top = box.top() * h, right = box.right() * w, bottom = box.bottom() * h;
                paint.setColor(hit.held() ? 0x997fa996 : hit.isDoor() ? MINT : 0xffc2d6ff);
                float length = Math.min(dp(12), Math.min(right - left, bottom - top) / 3);
                drawCorner(canvas, left, top, length, length);
                drawCorner(canvas, right, top, -length, length);
                drawCorner(canvas, left, bottom, length, -length);
                drawCorner(canvas, right, bottom, -length, -length);
            }
            paint.setColor(AMBER);
            paint.setStyle(Paint.Style.STROKE);
            for (var sign : signs) {
                var box = visibleBox(sign.box());
                if (box == null) {
                    continue;
                }
                canvas.drawRect(box.left() * w, box.top() * h, box.right() * w, box.bottom() * h, paint);
            }
            paint.setStyle(Paint.Style.FILL);
            var occupied = new ArrayList<RectF>();
            paint.setTextSize(dp(11));
            paint.setShadowLayer(dp(2), 0, dp(1), Color.BLACK);
            for (var door : numberedDoors) {
                drawLabel(canvas, door.hit(), door.overlayLabel(), occupied, w, h);
            }
            for (var hit : result.objects()) {
                if (!hit.isDoor()) {
                    drawLabel(canvas, hit, hit.displayLabel(), occupied, w, h);
                }
            }
            paint.clearShadowLayer();
        }

        private Findings.Box visibleBox(Findings.Box box) {
            return visibleBox(box, false);
        }

        private Findings.Box visibleBox(Findings.ObjectHit hit) {
            return visibleBox(hit.box(), hit.held());
        }

        private Findings.Box visibleBox(Findings.Box box, boolean held) {
            if (previewMotion == null || sceneMotion == null) {
                return box;
            }
            var projected = previewMotion.projectVisible(box, sceneMotion, held);
            return projected != null && projected.width() > .01f && projected.height() > .01f ? projected : null;
        }

        private void drawCorner(Canvas canvas, float x, float y, float dx, float dy) {
            canvas.drawLine(x, y, x + dx, y, paint);
            canvas.drawLine(x, y, x, y + dy, paint);
        }

        private void drawLabel(Canvas canvas, Findings.ObjectHit hit, String labelText,
                ArrayList<RectF> occupied, float w, float h) {
            float padding = dp(3);
            String label = TextUtils.ellipsize(labelText, paint, Math.max(0, w * .65f - 2 * padding),
                    TextUtils.TruncateAt.END).toString();
            float width = paint.measureText(label) + 2 * padding;
            float height = paint.descent() - paint.ascent() + 2 * padding;
            var box = visibleBox(hit);
            if (box == null) {
                return;
            }
            float x = Math.max(0, Math.min(box.left() * w, w - width));
            float top = box.top() * h;
            float[] positions = {top - height, top, box.bottom() * h};
            for (float y : positions) {
                if (y < 0 || y + height > h || width > w) {
                    continue;
                }
                var bounds = new RectF(x, y, x + width, y + height);
                if (occupied.stream().anyMatch(used -> RectF.intersects(used, bounds))) {
                    continue;
                }
                occupied.add(bounds);
                if (hit.isDoor() && !hit.held()) {
                    var touch = new RectF(bounds);
                    touch.inset(-dp(5), -dp(9));
                    tapTargets.put(touch, hit);
                }
                paint.setColor(hit.held() ? MUTED : hit.isDoor() ? MINT : 0xffe2ebff);
                canvas.drawText(label, x + padding, y + padding - paint.ascent(), paint);
                break;
            }
        }
    }
}
