package org.vicentric.indoorlens;

import java.util.Arrays;

final class DoorDistance {

    static final String UNAVAILABLE = "Door detected. Distance unavailable.";
    /**
     * Temporary hardcoded door height in meters until provided by the API.
     */
    static final float DEFAULT_DOOR_HEIGHT_METERS = 2.0f;
    private static final float[] EDGE_COLUMNS = {.025f, .075f, .13f, .19f, .81f, .87f, .925f, .975f};
    private static final float[] ROWS = {.27f, .43f, .59f, .75f};

    record Depth(int width, int height, short[] millimeters, byte[] confidence) {

        private int sample(float u, float v) {
            if (u < 0 || u >= 1 || v < 0 || v >= 1) {
                return 0;
            }
            int x = (int) (u * width), y = (int) (v * height);
            int[] samples = new int[25];
            int count = 0;
            for (int row = Math.max(0, y - 2); row <= Math.min(height - 1, y + 2); row++) {
                for (int col = Math.max(0, x - 2); col <= Math.min(width - 1, x + 2); col++) {
                    int i = row * width + col;
                    int z = Short.toUnsignedInt(millimeters[i]);
                    if (Byte.toUnsignedInt(confidence[i]) >= 128 && z >= 400 && z <= 5000) {
                        samples[count++] = z;
                    }
                }
            }
            if (count < 2) {
                return 0;
            }
            Arrays.sort(samples, 0, count);
            if (samples[count - 1] - samples[0] <= Math.max(150, samples[0] * .1f)) {
                return samples[count / 2];
            }
            // A patch can straddle the frame and a farther background. Use the nearer surface
            // only when it has enough confident pixels of its own.
            int needed = Math.max(3, (count * 2 + 4) / 5);
            if (needed <= count && samples[needed - 1] - samples[0] <= Math.max(150, samples[0] * .1f)) {
                return samples[needed / 2];
            }
            return 0;
        }
    }

    record EdgeReading(float meters, int validPatches) {}

    static EdgeReading readEdges(Depth depth, Findings.Box door, int rotation, float[] uv) {
        int[] samples = new int[EDGE_COLUMNS.length * ROWS.length];
        int valid = 0;
        for (int row = 0; row < ROWS.length; row++) {
            for (int col = 0; col < EDGE_COLUMNS.length; col++) {
                int sample = sampleDoor(depth, door, rotation, uv, EDGE_COLUMNS[col], ROWS[row]);
                samples[row * EDGE_COLUMNS.length + col] = sample;
                if (sample > 0) {
                    valid++;
                }
            }
        }
        // Agreement must span both vertical edges and more than one height.
        int[] inliers = new int[samples.length];
        int[] sorted = samples.clone();
        Arrays.sort(sorted);
        int nearest = 0;
        int last = 0;
        for (int near : sorted) {
            if (near == last) {
                continue;
            }
            last = near;
            if (nearest == 0) {
                nearest = near;
            }
            int leftRows = 0, rightRows = 0, count = 0;
            int[] columnRows = new int[EDGE_COLUMNS.length];
            for (int i = 0; i < samples.length; i++) {
                int value = samples[i];
                if (value < near || value > near + Math.max(190, near * .12f)) {
                    continue;
                }
                int rowBit = 1 << (i / EDGE_COLUMNS.length);
                int column = i % EDGE_COLUMNS.length;
                columnRows[column] |= rowBit;
                if (column < EDGE_COLUMNS.length / 2) {
                    leftRows |= rowBit;
                } else {
                    rightRows |= rowBit;
                }
                inliers[count++] = value;
            }
            boolean bothEdges = Integer.bitCount(leftRows) >= 2 && Integer.bitCount(rightRows) >= 2;
            boolean singleForegroundEdge = !bothEdges && Arrays.stream(columnRows)
                    .anyMatch(rows -> Integer.bitCount(rows) >= 3)
                    && separatesFromBackground(depth, door, rotation, uv, samples, near);
            if (bothEdges || singleForegroundEdge) {
                // A nearer surface on the door edges may be glass trim in front of the background.
                if (nearest + Math.max(220, near * .12f) < near) {
                    break;
                }
                Arrays.sort(inliers, 0, count);
                return new EdgeReading(inliers[count / 2] / 1000f, valid);
            }
        }
        return new EdgeReading(Float.NaN, valid);
    }

    private static boolean separatesFromBackground(Depth depth, Findings.Box door, int rotation,
            float[] uv, int[] edges, int near) {
        int background = 0, agreeingRows = 0;
        int minimumGap = Math.max(300, Math.round(near * .15f));
        for (float row : ROWS) {
            int middle = sampleDoor(depth, door, rotation, uv, .5f, row);
            if (middle < near + minimumGap) {
                continue;
            }
            if (background == 0) {
                background = middle;
            }
            if (Math.abs(background - middle) <= Math.max(220, background * .12f)) {
                agreeingRows++;
            }
        }
        if (agreeingRows < 2) {
            return false;
        }
        for (int edge : edges) {
            if (edge > near + Math.max(190, near * .12f)
                    && edge < background - Math.max(220, background * .12f)) {
                return false;
            }
        }
        return true;
    }

    private static int sampleDoor(Depth depth, Findings.Box door, int rotation, float[] uv, float x, float y) {
        var raw = ArGeometry.rawPoint(door.left() + x * door.width(), door.top() + y * door.height(), rotation);
        float u = uv[0] + raw[0] * (uv[2] - uv[0]) + raw[1] * (uv[4] - uv[0]);
        float v = uv[1] + raw[0] * (uv[3] - uv[1]) + raw[1] * (uv[5] - uv[1]);
        return depth.sample(u, v);
    }

    record Observation(long depthTimestamp, float[] world, float meters, boolean confirmed) {

        boolean agreesWith(Observation other) {
            return depthTimestamp != other.depthTimestamp && (confirmed || other.confirmed)
                    && ArGeometry.distance(world, other.world) <= Math.max(.22f, Math.min(meters, other.meters) * .12f);
        }
    }

    static float estimateFromHeight(Findings.Box door, int rotation, int rawWidth, int rawHeight,
            float[] focal, float doorHeightMeters) {
        if (door == null || rawWidth <= 0 || rawHeight <= 0 || doorHeightMeters <= 0
                || focal == null || focal.length < 2 || focal[0] <= 0 || focal[1] <= 0) {
            return Float.NaN;
        }
        var topRaw = ArGeometry.rawPoint(door.x(), door.top(), rotation);
        var bottomRaw = ArGeometry.rawPoint(door.x(), door.bottom(), rotation);
        float dx = (bottomRaw[0] - topRaw[0]) * rawWidth / focal[0];
        float dy = (bottomRaw[1] - topRaw[1]) * rawHeight / focal[1];
        float angularHeight = (float) Math.hypot(dx, dy);
        if (!Float.isFinite(angularHeight) || angularHeight <= .01f) {
            return Float.NaN;
        }
        float meters = doorHeightMeters / angularHeight;
        return Float.isFinite(meters) && meters >= .3f && meters <= 7f ? meters : Float.NaN;
    }

    static boolean isClippedVertically(Findings.Box door) {
        return door != null && (door.top() <= .02f || door.bottom() >= .98f);
    }

    static float estimateFromUprightHeight(Findings.Box door, int uprightHeight,
            float focalLengthPx, float doorHeightMeters) {
        if (door == null || uprightHeight <= 0 || focalLengthPx <= 0 || doorHeightMeters <= 0) {
            return Float.NaN;
        }
        float doorHeightPx = door.height() * uprightHeight;
        if (!Float.isFinite(doorHeightPx) || doorHeightPx <= 1f) {
            return Float.NaN;
        }
        float meters = (doorHeightMeters * focalLengthPx) / doorHeightPx;
        return Float.isFinite(meters) && meters >= .3f && meters <= 7f ? meters : Float.NaN;
    }

    static String response(float meters) {
        return response("Door", null, meters);
    }

    static String response(String doorLabel, String direction, float meters) {
        float rounded = Math.round(meters * 10) / 10f;
        String value = rounded == (int) rounded ? Integer.toString((int) rounded) : Float.toString(rounded);
        String name = doorLabel == null || doorLabel.isBlank() ? "Door" : doorLabel.trim();
        String where = direction == null || direction.isBlank() ? "" : ", " + direction.trim();
        return name + where + " about " + value + (rounded == 1f ? " meter away." : " meters away.");
    }
}
