package org.vicentric.indoorlens;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.Image;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.ar.core.ArCoreApk;
import com.google.ar.core.Config;
import com.google.ar.core.Coordinates2d;
import com.google.ar.core.Frame;
import com.google.ar.core.Pose;
import com.google.ar.core.Session;
import com.google.ar.core.TrackingState;
import com.google.ar.core.exceptions.CameraNotAvailableException;
import com.google.ar.core.exceptions.NotYetAvailableException;
import java.nio.ByteOrder;
import java.util.Comparator;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * A single timed depth measurement. CameraX resumes when this screen closes.
 */
public final class DistanceActivity extends Activity implements GLSurfaceView.Renderer {

    static final String RESPONSE = "distance_response";
    static final String OUTCOME = "distance_outcome";
    static final String MILLIMETERS = "distance_mm";
    static final String DIAGNOSTICS = "distance_diagnostics";
    static final String TRACE = "distance_trace";
    private static final String NO_DOOR = "No clear door in the center. Aim at the door and try again.";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy = new AtomicBoolean();
    private final ArBackground background = new ArBackground();
    private GLSurfaceView surface;
    private Session session;
    private boolean requestedInstall, surfaceRunning, done;
    private int sensorRotation, startRetries;
    private volatile boolean running, sawDoor, sawTracking, sawDepth;
    private volatile int generation;
    private int width, height, geometryWidth, geometryHeight, rotation = -1;
    private boolean textureBound;
    private long nextCapture, lastDepth;
    // The following objects are owned by the analysis worker.
    private IndoorDetector specialist, general;
    private long nextGeneralAt;
    private DoorDistance.Observation previous;
    private boolean previousTracking;
    private int analyzedGeneration = -1;
    private volatile int analyzedFrames, targetFrames, depthFrames, confirmedFrames;
    private volatile int weakTargets, edgeRejected, acceptedReadings, disagreementPairs;
    private volatile int depthWaits, sparseEdges, mostEdgePatches, notYetAvailableCount;
    private final long startedAt = SystemClock.elapsedRealtime();
    private final java.util.List<String> traceEvents = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    private final Runnable timeout = () -> {
        trace("timeout sawDoor=" + sawDoor + " sawTracking=" + sawTracking);
        complete(sawDoor ? "distance_unavailable" : "no_door", sawDoor ? DoorDistance.UNAVAILABLE : NO_DOOR, 0);
    };

    private record Capture(YuvFrame image, int rotation, float[] uv, float[] view,
            float[] focal, float[] principal, Pose pose, boolean tracking,
            long frameTimestamp) {}

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        var root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        // Keep the camera full-width while keeping controls inside the system bars.
        root.setFitsSystemWindows(true);
        root.setBackgroundColor(0xff101917);
        var prompt = new TextView(this);
        prompt.setText("Center the door in view.");
        prompt.setTextColor(0xfff3faf6);
        prompt.setTextSize(18);
        prompt.setGravity(Gravity.CENTER);
        prompt.setPadding(12, 16, 12, 16);
        root.addView(prompt);
        surface = new GLSurfaceView(this);
        surface.setEGLContextClientVersion(2);
        surface.setRenderer(this);
        surface.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.addView(surface, new LinearLayout.LayoutParams(-1, 0, 1));
        var cancel = new Button(this);
        cancel.setText("Cancel measurement");
        cancel.setOnClickListener(view -> finish());
        root.addView(cancel, new LinearLayout.LayoutParams(-1, -2));
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        startRetries = 0;
        startSession();
    }

    private void startSession() {
        if (done || isFinishing()) {
            return;
        }
        try {
            if (session == null) {
                if (ArCoreApk.getInstance().requestInstall(this, !requestedInstall)
                        == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    requestedInstall = true;
                    return;
                }
                session = new Session(this);
                var config = session.getConfig();
                config.setDepthMode(Config.DepthMode.DISABLED);
                config.setPlaneFindingMode(Config.PlaneFindingMode.DISABLED);
                config.setLightEstimationMode(Config.LightEstimationMode.DISABLED);
                config.setFocusMode(Config.FocusMode.AUTO);
                session.configure(config);
                var orientation = getSystemService(CameraManager.class)
                        .getCameraCharacteristics(session.getCameraConfig().getCameraId())
                        .get(CameraCharacteristics.SENSOR_ORIENTATION);
                sensorRotation = orientation == null ? 90 : orientation;
                trace("session_configured sensor_rot=" + sensorRotation);
            }
            session.resume();
            running = true;
            surface.onResume();
            surfaceRunning = true;
            main.postDelayed(timeout, 5800);
        } catch (CameraNotAvailableException busyCamera) {
            trace("camera_busy retry=" + startRetries);
            if (++startRetries <= 3) {
                main.postDelayed(this::startSession, 200);
            }else {
                complete("camera_busy", "Distance unavailable. The camera could not start.", 0);
            }
        } catch (Exception | LinkageError error) {
            Log.w("IndoorLensDistance", "Could not start depth", error);
            trace("start_error=" + error.getClass().getSimpleName() + " msg=" + error.getMessage());
            if (error.getMessage() != null && error.getMessage().contains("ARCore")) {
                complete("start_failed", "Please install Google Play Services for AR and try again.", 0);
                } else {
                complete("start_failed", "Distance measurement could not start on this phone.", 0);
            }
        }
    }

    @Override
    protected void onPause() {
        main.removeCallbacksAndMessages(null);
        running = false;
        generation++;
        if (surfaceRunning) {
            surface.onPause();
            surfaceRunning = false;
            session.pause();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (session != null) {
            session.close();
        }
        worker.execute(() -> {
            var detectors = new IndoorDetector[]{specialist, general};
            for (var detector : detectors) {
                if (detector == null) {
                    continue;
                }
                try {
                    detector.close();
                } catch (Exception error) {
                    Log.w("IndoorLensDistance", "Could not close detector", error);
                }
            }
        });
        worker.shutdown();
        super.onDestroy();
    }

    @Override
    public void onSurfaceCreated(GL10 gl, EGLConfig config) {
        textureBound = false;
        rotation = -1;
        nextCapture = 0;
        lastDepth = 0;
        try {
            background.create();
        } catch (RuntimeException error) {
            runOnUiThread(() -> complete("preview_failed", "Distance unavailable.", 0));
        }
    }

    @Override
    public void onSurfaceChanged(GL10 gl, int width, int height) {
        this.width = width;
        this.height = height;
    }

    @Override
    public void onDrawFrame(GL10 gl) {
        if (!running || width == 0 || height == 0) {
            return;
        }
        try {
            GLES20.glViewport(0, 0, width, height);
            int display = getWindowManager().getDefaultDisplay().getRotation();
            boolean changed = rotation != display || geometryWidth != width || geometryHeight != height;
            if (changed) {
                session.setDisplayGeometry(display, width, height);
                rotation = display;
                geometryWidth = width;
                geometryHeight = height;
            }
            if (!textureBound) {
                session.setCameraTextureName(background.texture());
                textureBound = true;
            }
            var frame = session.update();
            background.draw(frame, changed);
            long now = SystemClock.elapsedRealtime();
            if (frame.getTimestamp() == 0 || now < nextCapture || !busy.compareAndSet(false, true)) {
                return;
            }
            nextCapture = now + 400;
            int token = generation;
            try {
                var snapshot = capture(frame, (sensorRotation - display * 90 + 360) % 360);
                if (snapshot == null) {
                    nextCapture = now + 75;
                    busy.set(false);
                } else {
                    worker.execute(() -> measure(snapshot, token));
                }
            } catch (NotYetAvailableException temporarilyUnavailable) {
                notYetAvailableCount++;
                busy.set(false);
            } catch (Exception failure) {
                busy.set(false);
                throw failure;
            }
        } catch (Exception | LinkageError error) {
            Log.w("IndoorLensDistance", "Depth frame failed", error);
            runOnUiThread(() -> complete("frame_failed", "Distance unavailable.", 0));
        }
    }

    private Capture capture(Frame frame, int rotation) throws NotYetAvailableException {
        var camera = frame.getCamera();
        boolean tracking = camera.getTrackingState() == TrackingState.TRACKING;
        sawTracking |= tracking;
        try (Image image = frame.acquireCameraImage()) {
            int w = image.getWidth(), h = image.getHeight();
            float[] points = {0, 0, w, 0, 0, h}, uv = new float[6], view = new float[6];
            frame.transformCoordinates2d(Coordinates2d.IMAGE_PIXELS, points, Coordinates2d.TEXTURE_NORMALIZED, uv);
            frame.transformCoordinates2d(Coordinates2d.IMAGE_PIXELS, points, Coordinates2d.VIEW_NORMALIZED, view);
            var intrinsics = camera.getImageIntrinsics();
            return new Capture(YuvFrame.copy(image), rotation, uv, view, intrinsics.getFocalLength(),
                    intrinsics.getPrincipalPoint(), camera.getPose(), tracking, frame.getTimestamp());
        }
    }

    private void measure(Capture snapshot, int token) {
        Bitmap image = null;
        try {
            if (token != generation || !running) {
                return;
            }
            if (analyzedGeneration != token) {
                analyzedGeneration = token;
                previous = null;
                previousTracking = false;
                nextGeneralAt = 0;
            }
            analyzedFrames++;
            float[] f = snapshot.focal();
            trace("frame=" + analyzedFrames + " raw=" + snapshot.image().width() + "x" + snapshot.image().height()
                    + " rot=" + snapshot.rotation() + " focal=" + (f != null && f.length >= 2 ? f[0] + "," + f[1] : "null")
                    + " tracking=" + snapshot.tracking());
            image = snapshot.image().bitmap();
            if (snapshot.rotation() != 0) {
                var rotation = new Matrix();
                rotation.postRotate(snapshot.rotation());
                var upright = Bitmap.createBitmap(image, 0, 0, image.getWidth(), image.getHeight(), rotation, true);
                if (upright != image) {
                    image.recycle();
                }
                image = upright;
            }
            if (specialist == null) {
                specialist = new IndoorDetector(this, "door_detector.onnx", 320);
            }
            var specialistHits = specialist.detectDoors(image);
            var candidate = centered(specialistHits, snapshot, .36f);
            boolean confirmed = false;
            boolean generalRan = false;
            int generalHitsCount = 0;
            long now = SystemClock.elapsedRealtime();
            if (now >= nextGeneralAt) {
                generalRan = true;
                nextGeneralAt = now + 1200;
                if (general == null) {
                    general = new IndoorDetector(this, "indoor_detector.onnx", 640);
                }
                var generalHits = general.detect(image);
                generalHitsCount = generalHits.size();
                var direct = centered(generalHits, snapshot, .40f);
                if (direct != null && !direct.tentative()) {
                    candidate = direct;
                    confirmed = true;
                }
            }
            if (candidate == null || token != generation) {
                trace("no_centered_door spec_hits=" + specialistHits.size() + " gen_ran=" + generalRan + " gen_hits=" + generalHitsCount);
                return;
            }
            sawDoor = true;
            targetFrames++;
            if (confirmed) {
                confirmedFrames++;
            }
            if (!confirmed && candidate.score() < .46f) {
                weakTargets++;
                trace("weak_target score=" + candidate.score());
                return;
            }
            var box = candidate.box();
            float estimatedDepth = DoorDistance.estimateFromHeight(
                    box, snapshot.rotation(), snapshot.image().width(), snapshot.image().height(),
                    snapshot.focal(), DoorDistance.DEFAULT_DOOR_HEIGHT_METERS);
            trace(String.format(java.util.Locale.ROOT,
                    "est box=[%.3f,%.3f,%.3f,%.3f] score=%.3f conf=%s est_m=%.3f",
                    box.left(), box.top(), box.right(), box.bottom(), candidate.score(), confirmed, estimatedDepth));
            if (!Float.isFinite(estimatedDepth)) {
                edgeRejected++;
                trace("est_rejected");
                return;
            }
            var pixel = ArGeometry.rawPoint(box.x(), box.y(), snapshot.rotation());
            var point = ArGeometry.cameraPoint(pixel[0] * snapshot.image().width(),
                    pixel[1] * snapshot.image().height(), estimatedDepth, snapshot.focal(), snapshot.principal());
            if (point == null) {
                trace("point_null");
                return;
            }
            float meters = ArGeometry.distance(point, new float[3]);
            if (meters > 7) {
                trace("meters_out_of_range=" + meters);
                return;
            }
            acceptedReadings++;
            var reading = new DoorDistance.Observation(snapshot.frameTimestamp(),
                    snapshot.tracking() ? snapshot.pose().transformPoint(point) : point, meters, confirmed);
            boolean agrees = previous != null && (snapshot.tracking() && previousTracking
                    ? reading.agreesWith(previous)
                    : snapshot.frameTimestamp() != previous.depthTimestamp()
                            && (confirmed || previous.confirmed())
                            && Math.abs(meters - previous.meters()) <= Math.max(.22f, Math.min(meters, previous.meters()) * .12f));
            trace(String.format(java.util.Locale.ROOT,
                    "reading meters=%.3f agrees=%s has_prev=%s cur_conf=%s prev_conf=%s",
                    meters, agrees, previous != null, confirmed, previous != null && previous.confirmed()));
            if (agrees) {
                runOnUiThread(() -> {
                    if (token == generation) {
                        complete("measured", DoorDistance.response(meters), Math.round(meters * 1000));
                    }
                });
            } else if (previous != null) {
                disagreementPairs++;
            }
            previous = reading;
            previousTracking = snapshot.tracking();
        } catch (Exception | LinkageError error) {
            Log.w("IndoorLensDistance", "Could not measure door", error);
            trace("measure_error=" + error.getClass().getSimpleName() + " msg=" + error.getMessage());
        } finally {
            if (image != null) {
                image.recycle();
            }
            busy.set(false);
        }
    }

    private static Findings.ObjectHit centered(java.util.List<Findings.ObjectHit> hits, Capture snapshot, float minimum) {
        return hits.stream().filter(hit -> hit.isDoor() && hit.score() >= minimum)
                .map(hit -> java.util.Map.entry(hit, ArGeometry.viewBox(hit.box(), snapshot.rotation(), snapshot.view())))
                .filter(entry -> entry.getValue().height() >= .20f
                        && entry.getValue().left() <= .59f && entry.getValue().right() >= .41f)
                .min(Comparator.comparingDouble(entry -> Math.abs(entry.getValue().x() - .5f)))
                .map(java.util.Map.Entry::getKey).orElse(null);
    }

    private void trace(String event) {
        Log.d("IndoorLensDistance", event);
        synchronized (traceEvents) {
            if (traceEvents.size() < 120) {
                traceEvents.add((SystemClock.elapsedRealtime() - startedAt) + "ms " + event);
            }
        }
    }

    private void complete(String outcome, String response, int millimeters) {
        if (done || isFinishing()) {
            return;
        }
        done = true;
        running = false;
        String[] traceArray;
        synchronized (traceEvents) {
            traceArray = traceEvents.toArray(new String[0]);
        }
        setResult(RESULT_OK, new Intent().putExtra(RESPONSE, response).putExtra(OUTCOME, outcome)
                .putExtra(MILLIMETERS, millimeters).putExtra("tracking", sawTracking).putExtra("depth", sawDepth)
                .putExtra(TRACE, traceArray)
                .putExtra(DIAGNOSTICS, "frames=" + analyzedFrames + " target_frames=" + targetFrames
                        + " depth_frames=" + depthFrames + " confirmed_frames=" + confirmedFrames
                        + " weak_targets=" + weakTargets + " edge_rejected=" + edgeRejected
                        + " sparse_edges=" + sparseEdges + " max_edge_patches=" + mostEdgePatches
                        + " depth_waits=" + depthWaits + " not_ready=" + notYetAvailableCount
                        + " accepted_readings=" + acceptedReadings + " disagreements=" + disagreementPairs));
        finish();
    }
}
