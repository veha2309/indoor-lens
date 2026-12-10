package org.vicentric.indoorlens;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.AtomicFile;
import org.json.JSONArray;
import org.json.JSONObject;
import org.opencv.android.OpenCVLoader;
import org.opencv.android.Utils;
import org.opencv.calib3d.Calib3d;
import org.opencv.core.*;
import org.opencv.features2d.BFMatcher;
import org.opencv.features2d.ORB;
import org.opencv.features2d.SIFT;
import org.opencv.imgproc.Imgproc;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Serial-worker-owned photo library. ORB matches require geometric agreement. */
final class DoorLibrary implements AutoCloseable {
    record Label(String id, String name, int samples) {}
    private record Features(Mat descriptors, KeyPoint[] points, int width, int height) implements AutoCloseable {
        public void close() { descriptors.release(); }
    }
    private record Match(int inliers, int support, Findings.Box box) {}
    private static final Match NONE = new Match(0, 0, null);
    private static final class Reference {
        final String id, name;
        final Features features;
        final File file;
        Features siftFeatures;
        Reference(String id, String name, Features features, File file) {
            this.id=id; this.name=name; this.features=features; this.file=file;
        }
    }
    private final File root;
    private final AtomicFile index;
    private JSONArray records;
    private final List<Reference> references = new ArrayList<>();
    private final ORB orb;
    private final BFMatcher matcher;
    private final SIFT sift;
    private final BFMatcher siftMatcher;

    DoorLibrary(Context context) throws Exception {
        if (!OpenCVLoader.initLocal()) throw new IOException("Feature matching could not start.");
        root = new File(context.getFilesDir(), "door_labels");
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("Cannot create door library.");
        index = new AtomicFile(new File(root, "index.json"));
        records = (index.getBaseFile().exists() || new File(root, "index.json.bak").exists())
            ? new JSONArray(new String(index.readFully(), StandardCharsets.UTF_8)) : new JSONArray();
        orb = ORB.create(900);
        orb.setFastThreshold(12);
        matcher = BFMatcher.create(Core.NORM_HAMMING, false);
        sift = SIFT.create(650);
        siftMatcher = BFMatcher.create(Core.NORM_L2, false);
        try {
            for (int i = 0; i < records.length(); i++) {
                var record = records.getJSONObject(i);
                var photos = record.getJSONArray("photos");
                for (int j = 0; j < photos.length(); j++) {
                    Bitmap photo = BitmapFactory.decodeFile(new File(root, photos.getString(j)).getPath());
                    if (photo == null) throw new IOException("A saved door sample is unreadable.");
                    try {
                        references.add(new Reference(record.getString("id"), record.getString("name"), features(photo), new File(root, photos.getString(j))));
                    } finally { photo.recycle(); }
                }
            }
        } catch (Exception e) { close(); throw e; }
    }

    List<Label> labels() throws Exception {
        var result = new ArrayList<Label>();
        for (int i = 0; i < records.length(); i++) {
            var r = records.getJSONObject(i);
            result.add(new Label(r.getString("id"), r.getString("name"), r.getJSONArray("photos").length()));
        }
        return result;
    }

    void save(Bitmap photo, String existingId, String name) throws Exception {
        name = name.trim();
        if (name.isEmpty() || name.length() > 80) throw new IOException("Use a name of 1–80 characters.");
        var pending = new JSONArray(records.toString());
        JSONObject target = null;
        for (int i = 0; i < pending.length(); i++) {
            var r = pending.getJSONObject(i);
            if (r.getString("id").equals(existingId)) target = r;
            else if (r.getString("name").equalsIgnoreCase(name)) {
                throw new IOException("That label already exists. Choose it to add another angle.");
            }
        }
        if (existingId != null && target == null) throw new IOException("Saved label is missing.");
        if (target == null) {
            if (pending.length() >= 20) throw new IOException("The demo supports 20 door labels.");
            target = new JSONObject().put("id", UUID.randomUUID().toString()).put("name", name).put("photos", new JSONArray());
            pending.put(target);
        }
        var photos = target.getJSONArray("photos");
        if (photos.length() >= 12) throw new IOException("This label already has 12 samples.");
        Features features = features(photo);
        if (features.points().length < 45) {
            features.close();
            throw new IOException("Too little visual detail. Include the handle, frame and distinctive surroundings.");
        }
        String filename = UUID.randomUUID() + ".jpg";
        File file = new File(root, filename);
        try {
            try (var out = new FileOutputStream(file)) {
                if (!photo.compress(Bitmap.CompressFormat.JPEG, 92, out)) throw new IOException("Cannot save sample.");
            }
            photos.put(filename);
            FileOutputStream stream = null;
            try {
                stream = index.startWrite();
                stream.write(pending.toString().getBytes(StandardCharsets.UTF_8));
                index.finishWrite(stream);
            } catch (Exception e) { if (stream != null) index.failWrite(stream); throw e; }
            records = pending;
            references.add(new Reference(target.getString("id"), target.getString("name"), features, file));
        } catch (Exception e) {
            features.close();
            if (file.exists()) file.delete();
            throw e;
        }
    }

    // Identity only: projected sample geometry is used internally for verification,
    // and must never supply or alter the detector's object bounds.
    boolean hasSamples() { return !references.isEmpty(); }

    String recognize(Bitmap photo) {
        if (references.isEmpty()) return "";
        var matches = new HashMap<Reference, Match>();
        try (var query = features(photo)) {
            for (var reference : references) {
                matches.put(reference, match(reference.features, query, matcher));
            }
        }
        // A bounded fallback recovers scale and angle changes without adding a neural model.
        if (matches.values().stream().noneMatch(m -> m.inliers() >= 16)) {
            var shortlist = new ArrayList<>(references);
            shortlist.sort(Comparator.comparingInt((Reference ref) -> matches.get(ref).support()).reversed());
            try (var query = features(photo, true)) {
                for (var reference : shortlist.subList(0, Math.min(6, shortlist.size()))) {
                    Features sample = siftFeatures(reference);
                    if (sample == null) continue;
                    var alternate = match(sample, query, siftMatcher);
                    if (alternate.inliers() > matches.get(reference).inliers()) matches.put(reference, alternate);
                }
            }
        }
        var best = new HashMap<String, Map.Entry<Reference, Match>>();
        matches.entrySet().forEach(entry -> {
            var previous = best.get(entry.getKey().id);
            if (previous == null || previous.getValue().inliers() < entry.getValue().inliers()) {
                best.put(entry.getKey().id, entry);
            }
        });
        var ranked = new ArrayList<>(best.values());
        ranked.sort(Comparator.comparingInt((Map.Entry<Reference, Match> e) -> e.getValue().inliers()).reversed());
        for (var candidate : ranked) {
            Match evidence = candidate.getValue();
            if (evidence.inliers() < 12 || evidence.box() == null) continue;
            int competitor = 0;
            for (var other : ranked) {
                if (other == candidate) continue;
                competitor = Math.max(competitor, other.getValue().inliers());
            }
            if (evidence.inliers() < competitor * 1.3 + 4) continue;
            return candidate.getKey().name;
        }
        return "";
    }

    private Features siftFeatures(Reference reference) {
        if (reference.siftFeatures != null) return reference.siftFeatures;
        Bitmap photo = BitmapFactory.decodeFile(reference.file.getPath());
        if (photo == null) return null;
        try { reference.siftFeatures = features(photo, true); }
        finally { photo.recycle(); }
        return reference.siftFeatures;
    }

    private Features features(Bitmap image) { return features(image, false); }

    private Features features(Bitmap image, boolean useSift) {
        float scale = Math.min(1f, (useSift ? 800f : 960f) / Math.max(image.getWidth(), image.getHeight()));
        Bitmap sized = Bitmap.createScaledBitmap(image, Math.max(1, Math.round(image.getWidth() * scale)),
            Math.max(1, Math.round(image.getHeight() * scale)), true);
        Mat rgba = new Mat(), gray = new Mat(), descriptors = new Mat(), mask = new Mat();
        var points = new MatOfKeyPoint();
        try {
            Utils.bitmapToMat(sized, rgba);
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY);
            if (useSift) sift.detectAndCompute(gray, mask, points, descriptors);
            else orb.detectAndCompute(gray, mask, points, descriptors);
            return new Features(descriptors, points.toArray(), sized.getWidth(), sized.getHeight());
        } catch (RuntimeException e) { descriptors.release(); throw e; }
        finally {
            rgba.release(); gray.release(); mask.release(); points.release();
            if (sized != image) sized.recycle();
        }
    }

    private Match match(Features reference, Features query, BFMatcher matching) {
        if (reference.descriptors().empty() || query.descriptors().rows() < 2) return NONE;
        var neighbors = new ArrayList<MatOfDMatch>();
        var source = new ArrayList<Point>();
        var destination = new ArrayList<Point>();
        var used = new HashSet<Integer>();
        MatOfPoint2f from = new MatOfPoint2f(), to = new MatOfPoint2f();
        Mat mask = new Mat(), homography = null;
        try {
            matching.knnMatch(reference.descriptors(), query.descriptors(), neighbors, 2);
            for (var pair : neighbors) {
                var matches = pair.toArray();
                if (matches.length < 2 || matches[0].distance >= .76f * matches[1].distance
                        || !used.add(matches[0].trainIdx)) continue;
                source.add(reference.points()[matches[0].queryIdx].pt);
                destination.add(query.points()[matches[0].trainIdx].pt);
            }
            if (source.size() < 12) return new Match(0, source.size(), null);
            from.fromList(source); to.fromList(destination);
            homography = Calib3d.findHomography(from, to, Calib3d.RANSAC, 4, mask);
            if (homography.empty()) return new Match(0, source.size(), null);
            int inliers = Core.countNonZero(mask);
            Findings.Box box = projectedBox(homography, reference, query);
            boolean verified = inliers >= 12 && inliers >= source.size() * .5
                && spreadAcrossDoor(source, mask, reference) && box != null;
            return new Match(verified ? inliers : 0, source.size(), verified ? box : null);
        } finally {
            neighbors.forEach(Mat::release);
            from.release(); to.release(); mask.release();
            if (homography != null) homography.release();
        }
    }

    private static boolean spreadAcrossDoor(List<Point> points, Mat mask, Features features) {
        double left = features.width(), top = features.height(), right = 0, bottom = 0;
        for (int i = 0; i < points.size(); i++) {
            if (mask.get(i, 0)[0] == 0) continue;
            var point = points.get(i);
            left = Math.min(left, point.x); right = Math.max(right, point.x);
            top = Math.min(top, point.y); bottom = Math.max(bottom, point.y);
        }
        return right - left >= .2 * features.width() && bottom - top >= .2 * features.height()
            && (right - left) * (bottom - top) >= .08 * features.width() * features.height();
    }

    private static Findings.Box projectedBox(Mat homography, Features reference, Features query) {
        var source = new MatOfPoint2f(new Point(0,0), new Point(reference.width(),0),
            new Point(reference.width(),reference.height()), new Point(0,reference.height()));
        var destination = new MatOfPoint2f();
        try {
            Core.perspectiveTransform(source, destination, homography);
            var corners = destination.toArray();
            double left=query.width(), top=query.height(), right=0, bottom=0, area=0;
            for (int i=0;i<4;i++) {
                Point a=corners[i], b=corners[(i+1)%4], c=corners[(i+2)%4];
                if (!Double.isFinite(a.x) || !Double.isFinite(a.y)
                        || a.x < -.35*query.width() || a.x > 1.35*query.width()
                        || a.y < -.35*query.height() || a.y > 1.35*query.height()) return null;
                double cross=(b.x-a.x)*(c.y-b.y)-(b.y-a.y)*(c.x-b.x);
                if (cross <= 0) return null;
                area += a.x*b.y-b.x*a.y;
                left=Math.min(left,a.x);right=Math.max(right,a.x);
                top=Math.min(top,a.y);bottom=Math.max(bottom,a.y);
            }
            double fraction=area/(2*query.width()*query.height());
            if (fraction < .008 || fraction > 1.8) return null;
            return new Findings.Box(Findings.clip((float)left/query.width()), Findings.clip((float)top/query.height()),
                Findings.clip((float)right/query.width()), Findings.clip((float)bottom/query.height()));
        } finally { source.release();destination.release(); }
    }

    public void close() {
        references.forEach(r -> {
            r.features.close();
            if (r.siftFeatures != null) r.siftFeatures.close();
        });
        references.clear();
        orb.clear(); matcher.clear(); sift.clear(); siftMatcher.clear();
    }
}
