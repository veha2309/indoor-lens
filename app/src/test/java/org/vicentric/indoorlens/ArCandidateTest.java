package org.vicentric.indoorlens;

import org.junit.Test;
import static org.junit.Assert.*;

public class ArCandidateTest {
    @Test public void liveTableBelowPreviousPinThresholdCanConfirmWithThreeConsistentPositions() {
        var box = new Findings.Box(.2f, .2f, .8f, .8f);
        int required = ArCandidate.requiredObservations(new Findings.ObjectHit("Table", .45f, box));
        assertEquals(3, required);
        var first = new ArCandidate("Table", "", new float[]{0, 0, -2}, 1, required);
        var second = first.continueFrom(first, 1000);
        assertFalse(second.confirmed());
        assertTrue(first.continueFrom(second, 1000).confirmed());
        assertEquals(2, ArCandidate.requiredObservations(new Findings.ObjectHit("Table", .55f, box)));
        assertEquals(0, ArCandidate.requiredObservations(new Findings.ObjectHit("Table", .39f, box)));
        assertEquals(0, ArCandidate.requiredObservations(new Findings.ObjectHit("Chair", .45f, box)));
    }
    private ArCandidate candidate(float x,int required){
        return new ArCandidate("Door","",new float[]{x,0,-2},1,required);
    }
    @Test public void confidentDetectionRequiresTwoIndependentObservations(){
        var first=candidate(0,2);
        assertFalse(first.confirmed());
        assertTrue(candidate(.1f,2).continueFrom(first,1200).confirmed());
    }
    @Test public void tentativeDoorRequiresThreeConsistentObservations(){
        var second=candidate(.1f,3).continueFrom(candidate(0,3),1200);
        assertFalse(second.confirmed());
        assertTrue(candidate(.05f,3).continueFrom(second,1200).confirmed());
    }
    @Test public void movementLongGapsAndChangedIdentityDoNotAccumulateEvidence(){
        var first=candidate(0,2);
        assertFalse(candidate(.5f,2).continueFrom(first,1200).confirmed());
        assertFalse(candidate(0,2).continueFrom(first,6000).confirmed());
        assertFalse(candidate(0,2).continueFrom(first,0).confirmed());
        assertFalse(new ArCandidate("Cabinet","",new float[]{0,0,-2},1,2).matches(first,1200));
        assertFalse(new ArCandidate("Door","Cabin 1",new float[]{0,0,-2},1,2).matches(first,1200));
    }
}
