package org.vicentric.indoorlens;

import java.util.Collections;
import org.junit.Test;
import static org.junit.Assert.*;

public class DoorStabilizerTest {
    @Test public void demoRetainsDoorForTwoMissesOnlyWithLocalMotionEvidence() {
        var shift=new PreviewMotion.Transform(1,0,.07,0);
        stabilizer.update(detected,steady,1000);
        var first=stabilizer.update(missed,steady,1700,shift::map,shift::map).objects().get(0);
        var second=stabilizer.update(missed,steady,2400,shift::map,shift::map).objects().get(0);
        assertTrue(first.held());assertTrue(second.held());
        assertEquals(door.box().left()+.14f,second.box().left(),.001f);
        assertTrue(stabilizer.update(missed,steady,3100,shift::map,shift::map).objects().isEmpty());

        stabilizer.update(detected,steady,3800);
        assertTrue(stabilizer.update(missed,steady,4500,shift::map,box->null).objects().isEmpty());
    }
    @Test public void movingPreviewKeepsDoorThroughOneWeakerDetectionAndOneMiss() {
        var motion = new PreviewMotion.Transform(1, 0, .1, 0);
        stabilizer.update(detected, steady, 1000);
        var tentative = new Findings.ObjectHit("Door", .32f, motion.map(door.box()), false, true);
        var weak = new Findings.Scene(Collections.singletonList(tentative), Collections.emptyList(), true, true);
        var moved = stabilizer.update(weak, steady, 1700, motion).objects().get(0);
        assertFalse(moved.tentative());
        assertEquals(.2f, moved.box().left(), .001f);
        var held = stabilizer.update(missed, steady, 2400, motion).objects().get(0);
        assertTrue(held.held());
        assertEquals(.3f, held.box().left(), .001f);
        assertTrue(stabilizer.update(missed, steady, 3100, motion).objects().isEmpty());
    }

    @Test public void displayMotionIsRelativeToTheDetectorFrame() {
        var capture = new PreviewMotion.Sample(2, new PreviewMotion.Transform(1, 0, .2, 0));
        var newer = new PreviewMotion.Sample(2, new PreviewMotion.Transform(1, 0, .35, -.1));
        var mapped = newer.from(capture).map(door.box());
        assertEquals(.25f, mapped.left(), .001f);
        assertEquals(.1f, mapped.top(), .001f);
        assertNull(new PreviewMotion.Sample(3, PreviewMotion.Transform.IDENTITY).from(capture));
    }
    @Test public void arCanBridgeOneTentativeMissWithoutPromotingItToConfirmed(){
        var ar=new DoorStabilizer(true);
        var possible=new Findings.ObjectHit("Door",.32f,new Findings.Box(.1f,.2f,.4f,.9f),false,true);
        ar.update(new Findings.Scene(Collections.singletonList(possible),Collections.emptyList(),true,true),steady,1000);
        var held=ar.update(missed,steady,2000).objects().get(0);
        assertTrue(held.held());assertTrue(held.tentative());
        assertEquals("Possible door",held.displayLabel());
        assertEquals(missed,ar.update(missed,steady,3000));
    }

    private final DoorStabilizer stabilizer = new DoorStabilizer();
    private final Findings.ObjectHit door = new Findings.ObjectHit("Door", .9f, new Findings.Box(.1f, .2f, .4f, .9f));
    private final byte[] steady = new byte[24 * 24];
    private final Findings.Scene detected = new Findings.Scene(
        Collections.singletonList(door), Collections.emptyList(), true, true);
    private final Findings.Scene missed = new Findings.Scene(
        Collections.emptyList(), Collections.emptyList(), true, true);

    @Test public void holdsForOneMissAndDoesNotDuplicateARecoveredDoor() {
        assertEquals(detected, stabilizer.update(detected, steady, 1000));
        assertTrue(stabilizer.update(missed, steady, 2000).objects().get(0).held());
        assertEquals(missed, stabilizer.update(missed, steady, 3000));
        assertEquals(detected, stabilizer.update(detected, steady, 4000));
        assertEquals(detected, stabilizer.update(detected, steady, 5000));
    }

    @Test public void changedViewAndLongScanGapClearOldBoxes() {
        byte[] changed = steady.clone();
        java.util.Arrays.fill(changed, (byte) 100);
        stabilizer.update(detected, steady, 1000);
        assertEquals(missed, stabilizer.update(missed, changed, 2000));
        stabilizer.update(detected, changed, 3000);
        assertEquals(missed, stabilizer.update(missed, changed, 6000));
    }
}
