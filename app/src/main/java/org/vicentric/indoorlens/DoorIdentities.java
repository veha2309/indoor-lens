package org.vicentric.indoorlens;

import java.util.*;

/** Door numbers are local to one camera session. OCR evidence is counted once per captured image. */
final class DoorIdentities {
    interface Projection {
        Findings.Box map(Findings.Box box, PreviewMotion.Sample from, PreviewMotion.Sample to);
    }
    private static final class RepeatedText {
        long lastRead=Long.MIN_VALUE;
        int repeated, missing;
        String candidate="", value="";

        void read(String text,long scan){
            if(lastRead==scan)return;
            lastRead=scan;
            if(text.isEmpty()){
                candidate="";repeated=0;
                if(++missing>=3)value="";
                return;
            }
            missing=0;
            if(text.equalsIgnoreCase(candidate))repeated++;
            else {candidate=text;repeated=1;}
            if(repeated>=2 && !text.equalsIgnoreCase(value))value=candidate;
        }
    }
    private static final class Track {
        final int number;
        final RepeatedText sign=new RepeatedText(), savedName=new RepeatedText();
        Findings.Box box, lastDetection;
        PreviewMotion.Sample motion, detectionMotion;
        long seen;
        Track(int number){this.number=number;}
    }
    private record Match(int detection,Track track,float score) {}
    private final List<Track> tracks=new ArrayList<>();
    void reset(){tracks.clear();}

    private int freeNumber(){
        var reserved=new BitSet();
        for(var track:tracks)reserved.set(track.number);
        return reserved.nextClearBit(1);
    }

    List<Findings.NumberedDoor> update(Findings.Scene scene,Map<Findings.TextHit,Findings.ObjectHit> nearby,
            long scan, boolean readComplete, PreviewMotion.Sample motion,
            Projection tracked, Projection approximate) {
        var doors=distinctDoors(Findings.numberedDoors(scene,nearby));
        tracks.removeIf(track->scan-track.seen>5500);
        var matches=new ArrayList<Match>();
        for(var track:tracks){
            var local = tracked.map(track.box, track.motion, motion);
            var projected = approximate.map(track.lastDetection, track.detectionMotion, motion);
            var lastBox = scan - track.seen <= 3800 ? track.lastDetection : null;
            for(int i=0;i<doors.size();i++){
                var hit=doors.get(i).hit();
                float score=matchScore(hit, local, projected, lastBox);
                if(score>0)matches.add(new Match(i,track,score));
            }
        }
        var assigned=new Track[doors.size()];
        var used=new HashSet<Track>();
        matches.sort(Comparator.comparing((Match match) -> doors.get(match.detection()).hit().held())
            .thenComparing(Comparator.comparingDouble(Match::score).reversed()));
        for(var match:matches){
            if(assigned[match.detection()]==null && used.add(match.track()))assigned[match.detection()]=match.track();
        }
        var numbered=new ArrayList<Findings.NumberedDoor>();
        for(int i=0;i<doors.size();i++){
            var door=doors.get(i);
            Track track=assigned[i];
            if(track==null){
                if(door.hit().held())continue;
                if(door.hit().tentative()){
                    numbered.add(new Findings.NumberedDoor(0, door.hit(), "", ""));
                    continue;
                }
                track=new Track(freeNumber());tracks.add(track);
            }
            track.box=door.hit().box();track.motion=motion;
            if(!door.hit().held()){
                track.lastDetection=door.hit().box();track.detectionMotion=motion;track.seen=scan;
                if(readComplete){
                    if(scene.ocrOk())track.sign.read(door.sign(),scan);
                    track.savedName.read(door.savedName(),scan);
                }
            }
            numbered.add(new Findings.NumberedDoor(track.number,door.hit(),track.sign.value,track.savedName.value));
        }
        return numbered;
    }

    private static List<Findings.NumberedDoor> distinctDoors(List<Findings.NumberedDoor> doors) {
        var preferred = new ArrayList<>(doors);
        preferred.sort(Comparator.comparing((Findings.NumberedDoor door) -> door.hit().held())
            .thenComparing(door -> door.hit().tentative())
            .thenComparing(Comparator.comparingDouble((Findings.NumberedDoor door) -> door.hit().score()).reversed()));
        var selected = new HashSet<Findings.NumberedDoor>();
        for (var door : preferred) {
            var box = door.hit().box();
            if (selected.stream().noneMatch(other -> {
                var candidate = other.hit().box();
                return candidate.iou(box) >= .66f || (candidate.centersClose(box)
                    && candidate.intersection(box) >= .93f * Math.min(candidate.area(), box.area()));
            })) selected.add(door);
        }
        return doors.stream().filter(selected::contains).collect(java.util.stream.Collectors.toList());
    }

    private static float matchScore(Findings.ObjectHit hit, Findings.Box local,
                                    Findings.Box projected, Findings.Box prior) {
        float overlap = local == null ? 0 : local.iou(hit.box());
        if (overlap >= .28f) return 1 + overlap;
        if (hit.held()) return 0;

        overlap = projected == null ? 0 : projected.iou(hit.box());
        if (overlap >= .50f) return .5f + overlap / 2;
        if (projected != null || prior == null) return 0;

        overlap = prior.iou(hit.box());
        return overlap >= .55f
            && Math.abs(prior.x() - hit.box().x()) <= .30f * Math.min(prior.width(), hit.box().width())
            && Math.abs(prior.y() - hit.box().y()) <= .30f * Math.min(prior.height(), hit.box().height())
            ? overlap / 2 : 0;
    }
}
