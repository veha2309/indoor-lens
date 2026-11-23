package org.vicentric.indoorlens;

import static org.junit.Assert.*;

import java.util.List;
import org.junit.Test;

public final class DoorSearchTest {
    @Test public void singleDoorUsesItsCurrentPositionAndOmitsItsNumber() {
        var hit = door(.1f, .3f, false, false);
        var shifted = new Findings.Box(.7f, .1f, .9f, .9f);
        var visible = DoorSearch.visibleDoors(List.of(numbered(5, hit)), ignored -> shifted, false);
        assertEquals("Door on the right.", DoorSearch.describe(visible));
    }

    @Test public void searchDiscardsHeldAndUnprojectableDoorsAndKeepsUncertainty() {
        var possible = door(.1f, .35f, false, true);
        var lost = door(.2f, .4f, false, false);
        var held = door(.4f, .6f, true, false);
        var current = door(.55f, .85f, false, false);
        var doors = List.of(numbered(1, possible), numbered(2, lost), numbered(3, held), numbered(4, current));
        assertEquals("Door on the right.",
            DoorSearch.describe(DoorSearch.visibleDoors(doors, hit -> hit == lost ? null : hit.box(), false)));
        assertEquals("Door 4 on the right. Possible door 1 on the left.",
            DoorSearch.describe(DoorSearch.visibleDoors(doors, hit -> hit == lost ? null : hit.box(), true)));
    }

    @Test public void signTargetsOnlyFreshConfirmedDoorsNearTheCenter() {
        var offCenter = door(.07f, .27f, false, false);
        var tentative = door(.4f, .6f, false, true);
        var held = door(.4f, .6f, true, false);
        var current = door(.43f, .68f, false, false);
        assertNull(DoorSearch.signTarget(List.of(offCenter, tentative, held)));
        assertSame(current, DoorSearch.signTarget(List.of(offCenter, tentative, held, current)));
        var crop = DoorSearch.signRegion(current.box());
        assertTrue(crop.left() < current.box().left());
        assertTrue(crop.top() < current.box().top());
        assertTrue(crop.bottom() < current.box().bottom());
        assertEquals("ROOM 204", DoorSearch.unambiguousSign(List.of("Room\n204", "ROOM 204")));
        assertEquals("", DoorSearch.unambiguousSign(List.of("Room 204", "Room 205")));
    }

    @Test public void repeatedObservationBridgesABriefMissAndStaysPossible() {
        var possible = numbered(2, door(.1f, .35f, false, true));
        var motion = new PreviewMotion.Sample(0, PreviewMotion.Transform.IDENTITY);
        DoorIdentities.Projection aligned = (box, from, to) -> box;
        var first = DoorSearch.Candidate.observe(null, possible, motion, 1000, aligned);
        var second = DoorSearch.Candidate.observe(first, possible, motion, 1120, aligned);
        assertFalse(second.repeated());
        var missed = DoorSearch.Candidate.observe(second, null, motion, 1200, aligned);
        var third = DoorSearch.Candidate.observe(missed, possible, motion, 1330, aligned);
        assertTrue(third.repeated());
        assertTrue(third.door().hit().tentative());
        assertNull(DoorSearch.Candidate.observe(third, null, motion, 2000, aligned));
        var discontinuity = DoorSearch.Candidate.observe(third, possible, motion, 1400,
            (box, from, to) -> null);
        assertFalse(discontinuity.repeated());
    }

    @Test public void croppedHitsMapBackToThePreviewAndRejectCutOffOrWideBoxes() {
        var region = DoorSearch.SEARCH_REGION;
        var local = door(.2f, .4f, false, false);
        var mapped = DoorSearch.fromCrop(local, region, 650, 960);
        assertNotNull(mapped);
        assertEquals(.296f, mapped.box().left(), .001f);
        assertEquals(.82f, mapped.box().bottom(), .001f);
        assertTrue(mapped.tentative());
        assertNull(DoorSearch.fromCrop(door(.01f, .25f, false, false), region, 650, 960));
        assertNull(DoorSearch.fromCrop(door(.05f, .95f, false, false), region, 900, 500));
    }

    private static Findings.ObjectHit door(float left, float right, boolean held, boolean tentative) {
        return new Findings.ObjectHit("Door", .8f, new Findings.Box(left, .1f, right, .9f), held, tentative);
    }

    private static Findings.NumberedDoor numbered(int number, Findings.ObjectHit hit) {
        return new Findings.NumberedDoor(number, hit, "", "");
    }
}
