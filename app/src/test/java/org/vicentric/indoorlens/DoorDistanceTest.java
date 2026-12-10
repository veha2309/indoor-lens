package org.vicentric.indoorlens;

import static org.junit.Assert.*;

import java.util.Arrays;
import org.junit.Test;

public final class DoorDistanceTest {
    private static final Findings.Box DOOR = new Findings.Box(.2f, .15f, .8f, .9f);
    private static final float[] UV = {0, 0, 1, 0, 0, 1};

    @Test public void usesDoorEdgesWhenDepthThroughTheCenterIsFarther() {
        var depth = image(1900, 1910, 4000, 230);
        assertEquals(1.91f, meters(depth), .02f);
    }

    @Test public void declinesMissingUncertainAndConflictingEdgeDepth() {
        assertTrue(Float.isNaN(meters(image(1900, 0, 0, 240))));
        assertTrue(Float.isNaN(meters(image(1900, 0, 1920, 240))));
        assertTrue(Float.isNaN(meters(image(1900, 1930, 3900, 100))));
        assertTrue(Float.isNaN(meters(image(1900, 2800, 3900, 240))));
    }

    @Test public void acceptsOneContinuousFrameEdgeWithAgreeingFartherBackground() {
        assertEquals(1.9f, meters(image(1900, 0, 3900, 240)), .01f);
        assertEquals(1.9f, meters(image(1900, 3930, 3900, 240)), .01f);
    }

    @Test public void findsThinInsetRailsWithBackgroundInTheSamePatch() {
        var depth = image(3900, 3900, 3900, 235);
        for (int y = 28; y <= 80; y++) {
            Arrays.fill(depth.millimeters(), y * 100 + 30, y * 100 + 33, (short)1900);
            Arrays.fill(depth.millimeters(), y * 100 + 67, y * 100 + 70, (short)1910);
        }
        assertEquals(1.91f, meters(depth), .02f);
    }

    @Test public void requiresIndependentReadingsOfTheSameDoor() {
        var first = new DoorDistance.Observation(7, new float[]{0, 0, -2}, 2, true);
        assertFalse(first.agreesWith(new DoorDistance.Observation(7, new float[]{0, 0, -2}, 2, true)));
        assertFalse(first.agreesWith(new DoorDistance.Observation(8, new float[]{.8f, 0, -2}, 2, true)));
        assertTrue(first.agreesWith(new DoorDistance.Observation(8, new float[]{.1f, 0, -2}, 2, false)));
        assertEquals("Door about 2.5 meters away.", DoorDistance.response(2.48f));
        assertEquals("Door about 1.1 meters away.", DoorDistance.response(1.08f));
        assertEquals("Door about 1 meter away.", DoorDistance.response(1.02f));
        assertEquals("Cabin 1, in the center about 2.1 meters away.",
            DoorDistance.response("Cabin 1", "in the center", 2.12f));
    }

    @Test public void estimatesDistanceFromHardcodedDoorHeight() {
        var landscapeDoor = new Findings.Box(.35f, .1f, .65f, .9333333f);
        assertEquals(2.5f, DoorDistance.estimateFromHeight(
            landscapeDoor, 0, 640, 480, new float[]{500, 500}, DoorDistance.DEFAULT_DOOR_HEIGHT_METERS), .02f);

        var portraitDoor = new Findings.Box(.3f, .1f, .7f, .88125f);
        assertEquals(2.0f, DoorDistance.estimateFromHeight(
            portraitDoor, 90, 640, 480, new float[]{500, 500}, DoorDistance.DEFAULT_DOOR_HEIGHT_METERS), .02f);

        assertTrue(Float.isNaN(DoorDistance.estimateFromHeight(
            new Findings.Box(.3f, .2f, .7f, .2f), 90, 640, 480, new float[]{500, 500}, 2.0f)));
        assertEquals(2.0f, DoorDistance.estimateFromUprightHeight(
            new Findings.Box(.3f, .05f, .7f, .9614583f), 960, 875f, DoorDistance.DEFAULT_DOOR_HEIGHT_METERS), .02f);
        assertTrue(DoorDistance.isClippedVertically(new Findings.Box(.3f, .02f, .7f, .9f)));
        assertTrue(DoorDistance.isClippedVertically(new Findings.Box(.3f, .1f, .7f, .98f)));
        assertFalse(DoorDistance.isClippedVertically(new Findings.Box(.3f, .05f, .7f, .95f)));
    }

    private static DoorDistance.Depth image(int left, int right, int center, int confidence) {
        int width = 100, height = 100;
        var distances = new short[width * height];
        var quality = new byte[distances.length];
        Arrays.fill(quality, (byte) confidence);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                distances[y * width + x] = (short) (x < 34 ? left : x >= 66 ? right : center);
            }
        }
        return new DoorDistance.Depth(width, height, distances, quality);
    }

    private static float meters(DoorDistance.Depth depth) {
        return DoorDistance.readEdges(depth, DOOR, 0, UV).meters();
    }
}
