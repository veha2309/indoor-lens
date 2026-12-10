package org.vicentric.indoorlens;

import java.util.Arrays;
import java.util.List;

/** Uses agreeing motion inside each box, with scene motion for low-texture objects. */
final class BoxMotion {
    record Vector(float x,float y,float dx,float dy) {}
    record Estimate(Findings.Box box,boolean local) {}

    static Findings.Box move(Findings.Box box,List<Vector> flow,PreviewMotion.Transform fallback){
        return estimate(box,flow,fallback).box();
    }

    static Estimate estimate(Findings.Box box,List<Vector> flow,PreviewMotion.Transform fallback){
        float[] xs=new float[flow.size()],ys=new float[flow.size()];
        int count=0;
        for(var point:flow){
            if(point.x()<box.left() || point.x()>box.right() || point.y()<box.top() || point.y()>box.bottom())continue;
            xs[count]=point.dx();ys[count++]=point.dy();
        }
        if(count<4)return new Estimate(fallback.map(box),false);
        Arrays.sort(xs,0,count);Arrays.sort(ys,0,count);
        float dx=xs[count/2],dy=ys[count/2];
        int agreement=0;
        for(var point:flow){
            if(point.x()>=box.left() && point.x()<=box.right() && point.y()>=box.top() && point.y()<=box.bottom()
                    && Math.hypot(point.dx()-dx,point.dy()-dy)<.018)agreement++;
        }
        if(agreement<4 || agreement*3<count*2 || Math.hypot(dx,dy)>.22)return new Estimate(fallback.map(box),false);
        // Use local translation while preserving validated scene scale or rotation around this object's own center.
        double x=box.x()+dx-fallback.a()*box.x()+fallback.b()*box.y();
        double y=box.y()+dy-fallback.b()*box.x()-fallback.a()*box.y();
        return new Estimate(new PreviewMotion.Transform(fallback.a(),fallback.b(),x,y).map(box),true);
    }
}
