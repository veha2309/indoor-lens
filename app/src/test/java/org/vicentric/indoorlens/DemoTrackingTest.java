package org.vicentric.indoorlens;

import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public class DemoTrackingTest {
    @Test public void recoveryOnlyAddsStrongOrCorroboratedUprightDoorCandidates() {
        var existing=door(.12f);
        var weak=new Findings.ObjectHit("Door",.23f,existing.box());
        var neighbor=new Findings.ObjectHit("Door",.29f,door(.60f).box());
        var neighborStandard=new Findings.ObjectHit("Door",.25f,neighbor.box());
        var wide=new Findings.ObjectHit("Door",.9f,new Findings.Box(.1f,.1f,.9f,.29f));
        assertEquals(List.of(weak),Findings.recoverDoorCandidates(List.of(existing),List.of(),
            List.of(weak,neighbor,wide),606,960));
        assertEquals(List.of(neighbor),Findings.recoverDoorCandidates(List.of(),List.of(neighborStandard),
            List.of(weak,neighbor,wide),606,960));
    }
    @Test public void trackedDoorKeepsConfirmedSignAndNumberWithoutFreshOcr() {
        var ids=new DoorIdentities();var original=door(.12f);
        var text=new Findings.TextHit("Cabin 1",original.box());
        var scene=new Findings.Scene(List.of(original),List.of(text),true,true);
        update(ids,scene,Map.of(text,original),1000);
        update(ids,scene,Map.of(text,original),1750);
        var projected=door(.15f);
        var held=new Findings.ObjectHit("Door",.9f,projected.box(),true,false);
        var missed=new Findings.Scene(List.of(held),List.of(),true,false);
        var retained=update(ids,missed,Map.of(),2500).get(0);
        assertEquals(1,retained.number());assertEquals("Cabin 1",retained.sign());
        var reset=new PreviewMotion.Sample(2,PreviewMotion.Transform.IDENTITY);
        assertTrue(ids.update(missed,Map.of(),3200,true,reset,NO_PROJECTION,NO_PROJECTION).isEmpty());
    }
    @Test public void doorNumbersSurviveSeveralMissesAndExpiredNumbersAreReused() {
        var ids=new DoorIdentities();
        var original=new Findings.Scene(List.of(door(.12f)),List.of(),true,true);
        assertEquals(1,update(ids,original,Map.of(),1000).get(0).number());
        var missed=new Findings.Scene(List.of(),List.of(),true,true);
        update(ids,missed,Map.of(),2000);
        update(ids,missed,Map.of(),3200);
        var reset=new PreviewMotion.Sample(2,PreviewMotion.Transform.IDENTITY);
        assertEquals(1,ids.update(original,Map.of(),4400,true,reset,NO_PROJECTION,NO_PROJECTION).get(0).number());
        var other=new Findings.Scene(List.of(door(.65f)),List.of(),true,true);
        assertEquals(1,ids.update(other,Map.of(),10000,true,reset,(box,from,to)->box,NO_PROJECTION).get(0).number());
    }

    @Test public void nameMatchingChecksOneDoorPerScanAndReusesConfirmedNames() {
        var cache=new DoorNameCache();
        var hits=List.of(door(.12f),door(.55f));
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.Function<Findings.ObjectHit,String> recognize=hit->{
            calls.incrementAndGet();return hit==hits.get(0)?"Cabin 1":"Cabin 2";
        };
        for(int i=0;i<4;i++)cache.verify(hits,1000+i*700,STATIC_FRAME,(box,from,to)->box,recognize);
        assertEquals(4,calls.get());
        assertEquals(Map.of(hits.get(0),"Cabin 1",hits.get(1),"Cabin 2"),
            cache.verify(hits,3800,STATIC_FRAME,(box,from,to)->box,recognize));
        assertEquals(4,calls.get());
    }
    @Test public void anUprightStairPredictionYieldsOnlyToAnOverlappingDoor() {
        var door=door(.12f);
        var conflicting=new Findings.ObjectHit("Stairs",.8f,door.box());
        var separate=new Findings.ObjectHit("Stairs",.8f,new Findings.Box(.55f,.4f,.95f,.9f));
        assertEquals(List.of(door,separate),Findings.resolveDoorConflicts(List.of(conflicting,door,separate),606,960));
        assertEquals(List.of(conflicting),Findings.resolveDoorConflicts(List.of(conflicting),606,960));
    }

    @Test public void aFreshOverlappingDoorKeepsItsNumberAcrossABriefMotionReset() {
        var ids=new DoorIdentities();
        var original=new Findings.Scene(List.of(door(.12f)),List.of(),true,true);
        assertEquals(1,update(ids,original,Map.of(),1000).get(0).number());
        var moved=new Findings.Scene(List.of(door(.135f)),List.of(),true,true);
        var reset=new PreviewMotion.Sample(2,PreviewMotion.Transform.IDENTITY);
        assertEquals(1,ids.update(moved,Map.of(),1800,true,reset,NO_PROJECTION,NO_PROJECTION).get(0).number());
        var other=new Findings.Scene(List.of(door(.65f)),List.of(),true,true);
        assertEquals(2,ids.update(other,Map.of(),2400,true,reset,NO_PROJECTION,NO_PROJECTION).get(0).number());
    }
    private static final PreviewMotion.Sample STATIC_FRAME=new PreviewMotion.Sample(1,PreviewMotion.Transform.IDENTITY);
    private static final DoorIdentities.Projection NO_PROJECTION = (box, from, to) -> null;

    @Test public void adjacentDoorsCanMoveAtDifferentSpeeds() {
        var left=new Findings.Box(.12f,.2f,.32f,.9f);
        var right=new Findings.Box(.52f,.2f,.72f,.9f);
        var points=List.of(
            new BoxMotion.Vector(.15f,.3f,.08f,0),new BoxMotion.Vector(.28f,.3f,.08f,0),
            new BoxMotion.Vector(.15f,.7f,.08f,0),new BoxMotion.Vector(.28f,.7f,.08f,0),
            new BoxMotion.Vector(.55f,.3f,.02f,0),new BoxMotion.Vector(.68f,.3f,.02f,0),
            new BoxMotion.Vector(.55f,.7f,.02f,0),new BoxMotion.Vector(.68f,.7f,.02f,0));
        var scene=new PreviewMotion.Transform(1,0,.035,0);
        assertEquals(.20f,BoxMotion.move(left,points,scene).left(),.001f);
        assertEquals(.54f,BoxMotion.move(right,points,scene).left(),.001f);
        assertEquals(.155f,BoxMotion.move(left,points.subList(0,2),scene).left(),.001f);
    }

    @Test public void aDoorKeepsItsNumberWhenItsNeighborLeavesAndReturns() {
        var identities=new DoorIdentities();
        var left=door(.12f);var right=door(.55f);
        var both=new Findings.Scene(List.of(left,right),List.of(),true,true);
        assertEquals(2,update(identities,both,Map.of(),1000).get(1).number());
        var alone=new Findings.Scene(List.of(right),List.of(),true,true);
        assertEquals(2,update(identities,alone,Map.of(),1750).get(0).number());
        assertEquals(1,update(identities,both,Map.of(),2500).get(0).number());
    }

    @Test public void oneBadReadAndDuplicateCallbacksDoNotRenameADoorSign() {
        var identities=new DoorIdentities();var door=door(.12f);
        var good=new Findings.TextHit("Cabin 12",door.box());
        var bad=new Findings.TextHit("Cabin 72",door.box());
        var first=new Findings.Scene(List.of(door),List.of(good),true,true);
        assertEquals("",update(identities,first,Map.of(good,door),1000).get(0).sign());
        assertEquals("",update(identities,first,Map.of(good,door),1000).get(0).sign());
        assertEquals("Cabin 12",update(identities,first,Map.of(good,door),1750).get(0).sign());
        var incorrect=new Findings.Scene(List.of(door),List.of(bad),true,true);
        assertEquals("Cabin 12",update(identities,incorrect,Map.of(bad,door),2500).get(0).sign());
        assertEquals("Cabin 12",update(identities,first,Map.of(good,door),3250).get(0).sign());
    }

    @Test public void tentativeBoxesDoNotConsumeNumbersAndOverlappingDuplicatesShareOneBox() {
        var ids = new DoorIdentities();
        var left = door(.12f);
        var tentative = new Findings.ObjectHit("Door", .37f, left.box(), false, true);
        var possible = update(ids, new Findings.Scene(List.of(tentative), List.of(), true, false), Map.of(), 1000);
        assertEquals("Possible door", possible.get(0).overlayLabel());
        var duplicate = door(.14f);
        var right = door(.55f);
        var confirmed = new Findings.Scene(List.of(left, duplicate, right), List.of(), true, false);
        var visible = update(ids, confirmed, Map.of(), 1800);
        assertEquals(List.of(1, 2), visible.stream().map(Findings.NumberedDoor::number).toList());
        assertEquals(List.of(left, right), visible.stream().map(Findings.NumberedDoor::hit).toList());
        var recovered = update(ids, new Findings.Scene(List.of(tentative, right), List.of(), true, false),
            Map.of(), 2600);
        assertEquals("Possible door 1", recovered.get(0).overlayLabel());
        assertEquals(2, recovered.get(1).number());
    }

    @Test public void freshDoorCanReacquireItsNumberUsingPreviewMotionWhenLocalFeaturesAreLost() {
        var ids = new DoorIdentities();
        var left = door(.12f);
        var right = door(.62f);
        var original = new Findings.Scene(List.of(left, right), List.of(), true, false);
        update(ids, original, Map.of(), 1000);
        var current = new PreviewMotion.Sample(1, new PreviewMotion.Transform(1, 0, .12, 0), 8);
        var shiftedLeft = door(.26f);
        var shiftedRight = door(.74f);
        var moved = new Findings.Scene(List.of(shiftedLeft, shiftedRight), List.of(), true, false);
        var found = ids.update(moved, Map.of(), 1900, true, current, NO_PROJECTION,
            (box, from, to) -> to.from(from).map(box));
        assertEquals(List.of(1, 2), found.stream().map(Findings.NumberedDoor::number).toList());
    }

    private static Findings.ObjectHit door(float x){
        return new Findings.ObjectHit("Door",.9f,new Findings.Box(x,.2f,x+.23f,.9f));
    }

    private static List<Findings.NumberedDoor> update(DoorIdentities ids,Findings.Scene scene,
            Map<Findings.TextHit,Findings.ObjectHit> text,long timestamp){
        return ids.update(scene,text,timestamp,true,STATIC_FRAME,(box,from,to)->box,NO_PROJECTION);
    }
}
