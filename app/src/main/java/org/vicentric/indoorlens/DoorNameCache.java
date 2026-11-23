package org.vicentric.indoorlens;

import java.util.*;
import java.util.function.Function;

/** Bounded saved-name work for doors whose geometry still matches the preceding scan. */
final class DoorNameCache {
    private static final class Entry {
        Findings.Box box;
        PreviewMotion.Sample motion;
        long seen, checked;
        String tentative="", confirmed="";
        int misses;
    }
    private final List<Entry> recent=new ArrayList<>();

    void clear(){recent.clear();}

    Map<Findings.ObjectHit,String> verify(List<Findings.ObjectHit> hits,long now,PreviewMotion.Sample frame,
            DoorIdentities.Projection project,Function<Findings.ObjectHit,String> recognize){
        recent.removeIf(entry->now-entry.seen>2200 || entry.motion.segment()!=frame.segment());
        var current=new LinkedHashMap<Findings.ObjectHit,Entry>();
        var claimed=new HashSet<Entry>();
        for(var hit:hits){
            if(!hit.isDoor() || hit.held())continue;
            Entry best=null;
            float overlap=.61f;
            for(var entry:recent){
                if(claimed.contains(entry))continue;
                var projected=project.map(entry.box,entry.motion,frame);
                if(projected==null)continue;
                float score=projected.iou(hit.box());
                if(score>overlap){best=entry;overlap=score;}
            }
            if(best==null){best=new Entry();recent.add(best);}
            best.box=hit.box();best.motion=frame;best.seen=now;
            current.put(hit,best);claimed.add(best);
        }
        var due=current.entrySet().stream().filter(item->due(item.getValue(),now))
            .min(Comparator.comparingLong(item->item.getValue().checked));
        var names=new HashMap<Findings.ObjectHit,String>();
        if(due.isPresent()){
            var item=due.get();var entry=item.getValue();
            String name=recognize.apply(item.getKey());
            entry.checked=now;
            if(name.isEmpty()){
                entry.tentative="";
                if(++entry.misses>=2)entry.confirmed="";
            }else{
                entry.misses=0;
                if(name.equals(entry.tentative))entry.confirmed=name;
                entry.tentative=name;
                if(entry.confirmed.isEmpty())names.put(item.getKey(),name);
            }
        }
        current.forEach((hit,entry)->{
            if(!entry.confirmed.isEmpty())names.put(hit,entry.confirmed);
        });
        return names;
    }

    private static boolean due(Entry entry,long now){
        if(entry.checked==0)return true;
        if(!entry.tentative.isEmpty() && !entry.tentative.equals(entry.confirmed))return true;
        return now-entry.checked>=(entry.confirmed.isEmpty()?1800:6500);
    }
}
