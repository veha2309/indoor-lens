package org.vicentric.indoorlens;

import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;
import static org.junit.Assert.*;

public class FindingsTest {
    @Test public void savedNamesCannotAddObjectsOrChangeDetectorBounds() {
        var door = new Findings.ObjectHit("Door", .8f, new Findings.Box(.3f, .2f, .5f, .9f));
        var held = new Findings.ObjectHit("Door", .7f, new Findings.Box(.6f, .2f, .8f, .9f), true);
        var cabinet = new Findings.ObjectHit("Cabinet", .9f, new Findings.Box(.05f, .4f, .2f, .8f));
        var input = new Findings.Scene(Arrays.asList(door, held, cabinet),
            Collections.emptyList(), true, true);
        var calls = new java.util.ArrayList<Findings.ObjectHit>();
        var labeled = Findings.labelDoors(input, hit -> {
            calls.add(hit);
            return "Cabin 1 door";
        });
        assertSame(input.objects(), labeled.objects());
        assertEquals(Collections.singletonList(door), calls);
        assertEquals(Collections.singletonMap(door, "Cabin 1 door"), labeled.savedNames());
        assertSame(door.box(), labeled.objects().get(0).box());

        var empty = Findings.labelDoors(new Findings.Scene(Collections.emptyList(),
            Collections.emptyList(), true, true), hit -> {
                fail("A saved sample cannot create a detection");
                return "Cabin 1 door";
            });
        assertTrue(empty.objects().isEmpty());
        assertTrue(empty.savedNames().isEmpty());
    }

    @Test public void weakerDoorEvidenceIsTentativeWithoutLoweringOtherObjectThresholds() {
        float[][] prediction = new float[16][4];
        anchor(prediction, 0, 120, 320, 90, 300, 0, .32f);
        anchor(prediction, 1, 300, 320, 90, 300, 1, .28f);
        anchor(prediction, 2, 450, 320, 90, 120, 3, .32f);
        anchor(prediction, 3, 550, 320, 90, 300, 2, .7f);
        var objects = Findings.decode(prediction, 0, 0, 640, 640);
        assertEquals(2, objects.size());
        assertFalse(objects.get(0).tentative());
        assertTrue(objects.get(1).tentative());
        assertTrue(Findings.spokenSummary(new Findings.Scene(objects,
            Collections.emptyList(), true, true)).contains("Possible door 1"));
    }

    @Test public void letterboxingIsUndoneAndDoorClassesDoNotProduceDuplicateDoors() {
        float[][] prediction = new float[16][4];
        anchor(prediction, 0, 320, 320, 160, 320, 0, .8f);
        anchor(prediction, 1, 321, 321, 160, 320, 2, .7f);
        anchor(prediction, 2, 225, 320, 80, 100, 3, .95f);
        anchor(prediction, 3, 320, 320, 160, 320, 11, .1f);
        var result = Findings.decode(prediction, 160, 0, 320, 640);
        assertEquals(2, result.size());
        assertEquals("Door", result.get(0).label());
        assertEquals(.25f, result.get(0).box().left(), .001f);
        assertEquals(.75f, result.get(0).box().right(), .001f);
        assertEquals("Chair", result.get(1).label());
    }

    @Test public void textNearOneDoorIsShownButNoDoorIsInventedFromOcr() {
        var sign = new Findings.TextHit("Room 204", new Findings.Box(.2f, .12f, .27f, .17f));
        var poster = new Findings.TextHit("Meeting today", new Findings.Box(.7f, .12f, .9f, .2f));
        var first = new Findings.ObjectHit("Door", .9f, new Findings.Box(.1f, .22f, .4f, .9f));
        assertEquals(Collections.singletonMap(sign, first), Findings.nearbyText(new Findings.Scene(
            Collections.singletonList(first), Arrays.asList(sign, poster), true, true)));
        assertTrue(Findings.nearbyText(new Findings.Scene(
            Collections.emptyList(), Collections.singletonList(sign), true, true)).isEmpty());
    }

    @Test public void keepsSeparateOverlappingInstancesAndReportsTheirCount() {
        float[][] prediction = new float[16][4];
        anchor(prediction, 0, 240, 300, 200, 180, 3, .88f);
        anchor(prediction, 1, 244, 306, 195, 177, 3, .78f);
        anchor(prediction, 2, 300, 300, 200, 180, 3, .73f);
        anchor(prediction, 3, 280, 370, 250, 160, 4, .7f);
        var objects = Findings.decode(prediction, 0, 0, 640, 640);
        var scene = new Findings.Scene(objects, Collections.emptyList(), true, true);

        assertEquals(3, objects.size());
        assertEquals(Arrays.asList("2 chairs", "Table"), Findings.otherObjectCounts(scene));
        assertTrue(Findings.spokenSummary(scene).contains("2 chairs"));
    }

    @Test public void cabinetDrawersCountAsTheirCabinetAndSeparateColumnsStaySeparate() {
        float[][] prediction = new float[16][5];
        anchor(prediction, 0, 450, 250, 140, 80, 6, .85f);
        anchor(prediction, 1, 451, 329, 142, 78, 6, .8f);
        anchor(prediction, 2, 446, 404, 147, 76, 6, .75f);
        anchor(prediction, 3, 582, 322, 108, 82, 6, .7f);
        anchor(prediction, 4, 581, 402, 108, 80, 6, .68f);
        var objects = Findings.decode(prediction, 0, 0, 640, 640);

        assertEquals(2, objects.size());
        assertTrue(objects.get(0).box().height() > .30f);
        assertEquals(Collections.singletonList("2 cabinets"), Findings.otherObjectCounts(
            new Findings.Scene(objects, Collections.emptyList(), true, true)));
    }

    @Test public void doorPassAddsDistinctPanelsWithoutCountingHandlesOrCabinetsAsDoors() {
        float[][] prediction = new float[8][4];
        anchor(prediction, 0, 54, 170, 30, 100, 0, .51f);
        anchor(prediction, 1, 150, 178, 60, 155, 0, .44f);
        anchor(prediction, 2, 150, 174, 13, 37, 1, .9f);
        prediction[4][2] = .6f;
        anchor(prediction, 3, 245, 180, 66, 120, 0, .47f);
        var cabinet = new Findings.ObjectHit("Cabinet", .8f, new Findings.Box(.63f, .3f, .9f, .82f));
        var doorPass = Findings.decodeDoors(prediction, 9, 0, 302, 320);
        var merged = Findings.withDoorDetections(Collections.singletonList(cabinet), doorPass);
        assertEquals(2, merged.stream().filter(Findings.ObjectHit::isDoor).count());
        assertEquals(3, merged.size());
        assertEquals(3, Findings.withDoorDetections(merged, doorPass).size());
    }

    @Test public void textBetweenCompetingDoorsStaysUnassigned() {
        var sign = new Findings.TextHit("Exit", new Findings.Box(.43f, .2f, .45f, .24f));
        var left = new Findings.ObjectHit("Door", .9f, new Findings.Box(.1f, .28f, .4f, .95f));
        var right = new Findings.ObjectHit("Door", .7f, new Findings.Box(.49f, .28f, .8f, .95f));
        var scene = new Findings.Scene(Arrays.asList(left, right), Collections.singletonList(sign), true, true);
        assertTrue(Findings.nearbyText(scene).isEmpty());
        assertEquals("Door 1 on the left. Door 2 on the right. Text in view reads Exit.", Findings.spokenSummary(scene));
    }

    @Test public void spokenSummaryPairsSignsOnlyWithFreshDoorDetections() {
        var left = new Findings.ObjectHit("Door", .9f, new Findings.Box(.1f, .22f, .4f, .9f));
        var right = new Findings.ObjectHit("Door", .7f, new Findings.Box(.6f, .22f, .9f, .9f), true);
        var room = new Findings.TextHit("Room 204", new Findings.Box(.2f, .3f, .27f, .35f));
        var exit = new Findings.TextHit("Exit", new Findings.Box(.7f, .3f, .78f, .35f));
        var scene = new Findings.Scene(Arrays.asList(right, left), Arrays.asList(room, exit), true, true);
        assertEquals("Door 1 on the left. Sign reads Room 204. Door 2 last seen on the right. Text in view reads Exit.",
            Findings.spokenSummary(scene));
    }

    @Test public void doorNumbersAndLabelsFollowPositionRatherThanDetectorOrder() {
        var left = new Findings.ObjectHit("Door", .43f, new Findings.Box(.10f, .2f, .45f, .95f), false, true);
        var right = new Findings.ObjectHit("Door", .93f, new Findings.Box(.49f, .2f, .88f, .95f));
        var room = new Findings.TextHit("Room 204", new Findings.Box(.40f, .35f, .44f, .40f));
        var exit = new Findings.TextHit("Exit", new Findings.Box(.67f, .14f, .74f, .19f));
        var scene = new Findings.Scene(Arrays.asList(right, left), Arrays.asList(exit, room), true, true);
        var nearby = Findings.nearbyText(scene);
        assertEquals(left, nearby.get(room));
        assertEquals(right, nearby.get(exit));
        var numbered = Findings.numberedDoors(scene, nearby);
        assertEquals("Possible door 1 · Room 204", numbered.get(0).overlayLabel());
        assertEquals("Door 2 · Exit", numbered.get(1).overlayLabel());
        assertEquals("Door 2 on the right. Sign reads Exit. Possible door 1 on the left.",
            Findings.spokenSummary(scene));
    }

    @Test public void savedDoorNameAppearsWithSignAndInSpeech() {
        var door = new Findings.ObjectHit("Door", .9f, new Findings.Box(.1f, .2f, .4f, .9f));
        var sign = new Findings.TextHit("204", new Findings.Box(.2f, .3f, .3f, .4f));
        var scene = new Findings.Scene(Collections.singletonList(door), Collections.singletonList(sign),
            true, true, Collections.singletonMap(door, "Cabin 1 door"));
        var numbered = Findings.numberedDoors(scene, Findings.nearbyText(scene));
        assertEquals("Cabin 1 door · 204", numbered.get(0).overlayLabel());
        assertEquals("Cabin 1 door on the left. Sign reads 204.", Findings.spokenSummary(scene));
    }

    @Test public void spokenSummaryUsesCurrentPreviewAndOmitsOutOfViewFindings() {
        var door = new Findings.ObjectHit("Door", .9f, new Findings.Box(.1f, .2f, .3f, .9f));
        var stairs = new Findings.ObjectHit("Stairs", .8f, new Findings.Box(.4f, .55f, .6f, .85f));
        var chair = new Findings.ObjectHit("Chair", .8f, new Findings.Box(.63f, .3f, .9f, .82f));
        var sign = new Findings.TextHit("Exit", new Findings.Box(.65f, .1f, .8f, .2f));
        var scene = new Findings.Scene(Arrays.asList(door, stairs, chair), Collections.singletonList(sign), true, true);
        var numbered = Findings.numberedDoors(scene, Findings.nearbyText(scene));
        String spoken = Findings.spokenSummary(scene, numbered, false, (box, held) -> {
            if (box.equals(door.box())) return new Findings.Box(.7f, .2f, .9f, .9f);
            if (box.equals(chair.box())) return new Findings.Box(1.1f, .3f, 1.4f, .82f);
            return box.equals(sign.box()) ? null : box;
        });
        assertEquals("Door 1 on the right. Possible stairs in the center.", spoken);
    }

    @Test public void spokenSummaryReportsEmptyScansAndSeparateTextStatus() {
        var empty = Collections.<Findings.ObjectHit>emptyList();
        var scene = new Findings.Scene(empty, Collections.emptyList(), true, false);
        assertEquals("No clear objects in view. Checking for text.",
            Findings.spokenSummary(scene, Collections.emptyList(), true, (box, held) -> box));
        assertEquals("No clear objects in view. Text scan unavailable.", Findings.spokenSummary(scene));
        assertEquals("Object scan unavailable. Text scan unavailable.",
            Findings.spokenSummary(new Findings.Scene(empty, Collections.emptyList(), false, false)));
    }

    private static void anchor(float[][] data, int index, float x, float y, float w, float h, int cls, float score) {
        data[0][index] = x;
        data[1][index] = y;
        data[2][index] = w;
        data[3][index] = h;
        data[4 + cls][index] = score;
    }
}
