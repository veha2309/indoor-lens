package org.vicentric.indoorlens;

import java.util.ArrayList;

/** Keeps a door visible for one sampled miss when the camera view is steady. */
final class DoorStabilizer {
    private final boolean holdTentative;
    DoorStabilizer(){this(false);}
    DoorStabilizer(boolean holdTentative){this.holdTentative=holdTentative;}
    private static final long MAX_SCAN_GAP_MS = 2000;
    private Findings.Scene previous;
    private byte[] previousLuma;
    private long previousTime;
    private java.util.Map<Findings.ObjectHit,Integer> misses=java.util.Collections.emptyMap();

    Findings.Scene update(Findings.Scene current, byte[] luma, long timestamp, PreviewMotion.Transform movement) {
        return update(current,luma,timestamp,movement==null?null:movement::map);
    }

    Findings.Scene update(Findings.Scene current, byte[] luma, long timestamp,
                          java.util.function.UnaryOperator<Findings.Box> movement) {
        return update(current,luma,timestamp,movement,null);
    }

    Findings.Scene update(Findings.Scene current,byte[] luma,long timestamp,
            java.util.function.UnaryOperator<Findings.Box> movement,
            java.util.function.UnaryOperator<Findings.Box> locallyTracked) {
        var last=previous;
        long gap=timestamp-previousTime;
        if(locallyTracked!=null && (movement==null || last==null || !last.objectsOk()
                || !current.objectsOk() || gap<=0 || gap>MAX_SCAN_GAP_MS)){
            previous=current;previousLuma=luma;previousTime=timestamp;misses=java.util.Collections.emptyMap();
            return current;
        }
        if(movement==null || last==null || !last.objectsOk() || !current.objectsOk() || gap<=0 || gap>MAX_SCAN_GAP_MS)
            return update(current,luma,timestamp);

        var remaining=new ArrayList<>(current.objects());
        var displayed=new ArrayList<Findings.ObjectHit>();
        var nextMisses=new java.util.HashMap<Findings.ObjectHit,Integer>();
        for(var old:last.objects()){
            int missed=misses.getOrDefault(old,old.held()?1:0);
            if(old.held() && (locallyTracked==null || !old.isDoor()))continue;
            var predicted=movement.apply(old.box());
            if(predicted==null || predicted.width()<.015f || predicted.height()<.015f)continue;
            var matched=remaining.stream().filter(hit->hit.label().equals(old.label()) && predicted.iou(hit.box())>.38f)
                .max(java.util.Comparator.comparingDouble(hit->predicted.iou(hit.box()))).orElse(null);
            if(matched!=null){
                remaining.remove(matched);
                // A weaker re-detection should not demote a confirmed door in the same place.
                displayed.add(new Findings.ObjectHit(matched.label(),matched.score(),
                    blend(matched.box(),predicted),false,old.tentative() && matched.tentative()));
                continue;
            }
            // Only local door evidence can extend a box without a fresh detection in the demo.
            Findings.Box holdBox=predicted;
            if(locallyTracked!=null){
                if(!old.isDoor() || missed>=2)continue;
                holdBox=locallyTracked.apply(old.box());
                if(holdBox==null)continue;
            }else if(missed>=1)continue;
            var retainedBox=holdBox;
            if(missed>0 && remaining.stream().anyMatch(hit->retainedBox.iou(hit.box())>.76f))continue;
            remaining.removeIf(hit->retainedBox.iou(hit.box())>.76f);
            var held=new Findings.ObjectHit(old.label(),old.score(),retainedBox,true,old.tentative());
            displayed.add(held);
            nextMisses.put(held,missed+1);
        }
        displayed.addAll(remaining);
        previous=new Findings.Scene(new ArrayList<>(displayed.subList(0,Math.min(Findings.MAX_OBJECTS,displayed.size()))),
            current.text(),current.objectsOk(),current.ocrOk());
        previousTime=timestamp;
        previousLuma=luma;
        misses=nextMisses;
        return previous;
    }

    private static Findings.Box blend(Findings.Box detected, Findings.Box predicted) {
        if(detected.iou(predicted)<.65f)return detected;
        float keep=.28f;
        return new Findings.Box(detected.left()*(1-keep)+predicted.left()*keep,
            detected.top()*(1-keep)+predicted.top()*keep,detected.right()*(1-keep)+predicted.right()*keep,
            detected.bottom()*(1-keep)+predicted.bottom()*keep);
    }

    Findings.Scene update(Findings.Scene current, byte[] luma, long timestamp) {
        var last = previous;
        var lastLuma = previousLuma;
        long gap = timestamp - previousTime;
        // Store the raw observations so that a held box can never carry across two misses.
        previous = current;
        previousLuma = luma;
        previousTime = timestamp;
        misses=java.util.Collections.emptyMap();
        if (!current.objectsOk() || last == null || !last.objectsOk()
                || gap < 0 || gap > MAX_SCAN_GAP_MS
                || !looksSteady(lastLuma, luma)) return current;

        var displayed = new ArrayList<>(current.objects());
        for (var hit : last.objects()) {
            if (displayed.size() >= Findings.MAX_OBJECTS) break;
            if (hit.isDoor() && (!hit.tentative() || holdTentative) && current.objects().stream().noneMatch(
                    match -> match.isDoor() && match.box().centersClose(hit.box())
                        && match.box().iou(hit.box()) > .25f)) {
                displayed.add(new Findings.ObjectHit(hit.label(), hit.score(), hit.box(), true, hit.tentative()));
            }
        }
        return new Findings.Scene(displayed, current.text(), current.objectsOk(), current.ocrOk());
    }

    static boolean looksSteady(byte[] previous, byte[] current) {
        if (previous == null || previous.length != current.length) return false;
        int difference = 0;
        int changedPixels = 0;
        for (int i = 0; i < current.length; i++) {
            int delta = Math.abs(Byte.toUnsignedInt(previous[i]) - Byte.toUnsignedInt(current[i]));
            difference += delta;
            if (delta > 18) changedPixels++;
        }
        return difference <= 6 * current.length && changedPixels * 10 <= current.length;
    }
}
