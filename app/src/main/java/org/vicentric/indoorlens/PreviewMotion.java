package org.vicentric.indoorlens;

import android.os.SystemClock;
import androidx.camera.core.ImageProxy;
import org.opencv.android.OpenCVLoader;
import org.opencv.calib3d.Calib3d;
import org.opencv.core.*;
import org.opencv.imgproc.Imgproc;
import org.opencv.video.Video;
import java.util.ArrayList;

/** Estimates preview motion from small luminance frames between detector runs. */
final class PreviewMotion implements AutoCloseable {
    private static final int SIDE = 160;
    record Transform(double a,double b,double x,double y) {
        static final Transform IDENTITY = new Transform(1,0,0,0);
        Transform then(Transform next) {
            return new Transform(next.a*a-next.b*b,next.b*a+next.a*b,
                next.a*x-next.b*y+next.x,next.b*x+next.a*y+next.y);
        }
        Transform inverse() {
            double scale=a*a+b*b;
            return new Transform(a/scale,-b/scale,(-a*x-b*y)/scale,(b*x-a*y)/scale);
        }
        Findings.Box map(Findings.Box box) {
            double left=1,top=1,right=0,bottom=0;
            for(float px:new float[]{box.left(),box.right()})for(float py:new float[]{box.top(),box.bottom()}){
                double qx=a*px-b*py+x,qy=b*px+a*py+y;
                left=Math.min(left,qx);right=Math.max(right,qx);top=Math.min(top,qy);bottom=Math.max(bottom,qy);
            }
            return new Findings.Box(Findings.clip((float)left),Findings.clip((float)top),
                Findings.clip((float)right),Findings.clip((float)bottom));
        }
    }
    record Sample(int segment,Transform transform,long sequence) {
        Sample(int segment,Transform transform){this(segment,transform,0);}
        Transform from(Sample before){return before.segment==segment?before.transform.inverse().then(transform):null;}
    }
    private record Flow(Transform shift, java.util.List<BoxMotion.Vector> vectors) {}
    private record Step(long frame, Flow flow) {}
    private record History(Sample sample,java.util.List<Step> steps) {}

    private Mat previous;
    private volatile History history=new History(new Sample(0,Transform.IDENTITY),java.util.List.of());
    private long lastFrame;
    private int rotation=-1;
    private boolean initialized, available;

    Sample latest(){return history.sample();}

    Findings.Box project(Findings.Box box,Sample captured) {
        return project(box,captured,null);
    }

    Findings.Box project(Findings.Box box,Sample captured,Sample destination) {
        return project(box,captured,destination,0);
    }

    Findings.Box projectTracked(Findings.Box box,Sample captured,Sample destination) {
        if(destination.sequence()<=captured.sequence())return null;
        return project(box,captured,destination,2);
    }

    Findings.Box projectVisible(Findings.Box box,Sample captured,boolean held) {
        return project(box,captured,null,held?2:1);
    }

    Findings.Box projectForReacquisition(Findings.Box box, Sample captured, Sample destination) {
        return project(box, captured, destination, 1);
    }

    private Findings.Box project(Findings.Box box,Sample captured,Sample destination,int quality) {
        var frames=history;
        Sample target=destination==null?frames.sample():destination;
        var sceneShift=target.from(captured);
        if(sceneShift==null || target.sequence()<captured.sequence())return null;
        if(target.sequence()==captured.sequence())return box;
        if(frames.steps().isEmpty() || captured.sequence()+1<frames.steps().get(0).frame())
            return quality==0?sceneShift.map(box):null;
        int steps=0,local=0,unsupported=0;
        for(var step:frames.steps()){
            if(step.frame()<=captured.sequence())continue;
            if(step.frame()>target.sequence())break;
            var estimate=BoxMotion.estimate(box,step.flow().vectors(),step.flow().shift());
            box=estimate.box();
            steps++;
            if(estimate.local()){local++;unsupported=0;}
            else unsupported++;
            if(box.width()<.01f || box.height()<.01f)return null;
        }
        if(quality==2 && (steps==0 || local*2<steps || unsupported>=4))return null;
        if(quality==1 && unsupported>=5){
            var displacement=sceneShift.map(new Findings.Box(.4f,.4f,.6f,.6f));
            if(Math.hypot(displacement.x()-.5,displacement.y()-.5)>.016
                    || Math.abs(displacement.width()-.2)>.014 || Math.abs(displacement.height()-.2)>.014)return null;
        }
        return box;
    }

    void observe(ImageProxy image, boolean capture){
        long now=SystemClock.elapsedRealtime();
        if(!capture && now-lastFrame<72)return;
        if(!initialized){available=OpenCVLoader.initLocal();initialized=true;}
        if(!available)return;
        Mat current=thumbnail(image);
        try {
            int angle=image.getImageInfo().getRotationDegrees();
            if(previous!=null && angle==rotation && now-lastFrame<350){
                Flow flow=estimate(previous,current);
                var latest=latest();
                if(flow!=null){
                    var steps=new ArrayList<>(history.steps());
                    if(steps.size()>=40)steps.remove(0);
                    steps.add(new Step(latest.sequence()+1,flow));
                    history=new History(new Sample(latest.segment(),latest.transform().then(flow.shift()),
                        latest.sequence()+1),java.util.Collections.unmodifiableList(steps));
                }else reset();
            }else if(previous!=null)reset();
            rotation=angle;
            lastFrame=now;
        }finally{
            if(previous!=null)previous.release();
            previous=current;
        }
    }

    void disable(){
        close();initialized=true;available=false;
        reset();
    }

    private void reset(){
        var latest=latest();
        history=new History(new Sample(latest.segment()+1,Transform.IDENTITY,latest.sequence()+1),java.util.List.of());
    }

    private static Mat thumbnail(ImageProxy image){
        var crop=image.getCropRect();
        var y=image.getPlanes()[0];
        var bytes=y.getBuffer();
        int base=bytes.position(), angle=image.getImageInfo().getRotationDegrees();
        byte[] pixels=new byte[SIDE*SIDE];
        for(int row=0;row<SIDE;row++)for(int col=0;col<SIDE;col++){
            int sx=col,sy=row;
            switch(angle){
                case 90 -> {sx=row;sy=SIDE-1-col;}
                case 180 -> {sx=SIDE-1-col;sy=SIDE-1-row;}
                case 270 -> {sx=SIDE-1-row;sy=col;}
            }
            int px=crop.left+(2*sx+1)*crop.width()/(2*SIDE);
            int py=crop.top+(2*sy+1)*crop.height()/(2*SIDE);
            pixels[row*SIDE+col]=bytes.get(base+py*y.getRowStride()+px*y.getPixelStride());
        }
        Mat frame=new Mat(SIDE,SIDE,CvType.CV_8UC1);frame.put(0,0,pixels);return frame;
    }

    private static Flow estimate(Mat from,Mat to){
        var corners=new MatOfPoint();var before=new MatOfPoint2f();var after=new MatOfPoint2f();
        var status=new MatOfByte();var errors=new MatOfFloat();var inliers=new Mat();Mat fit=null;
        try{
            Imgproc.goodFeaturesToTrack(from,corners,65,.015,5);
            Point[] input=corners.toArray();
            if(input.length<8)return stationary(from,to);
            before.fromArray(input);
            Video.calcOpticalFlowPyrLK(from,to,before,after,status,errors);
            var targets=after.toArray();var ok=status.toArray();var error=errors.toArray();
            var src=new ArrayList<Point>();var dst=new ArrayList<Point>();
            for(int i=0;i<input.length;i++)if(ok[i]!=0 && error[i]<25){src.add(input[i]);dst.add(targets[i]);}
            if(src.size()<8)return stationary(from,to);
            before.fromList(src);after.fromList(dst);
            fit=Calib3d.estimateAffinePartial2D(before,after,inliers,Calib3d.RANSAC,2,150,.98,5);
            if(fit.empty() || Core.countNonZero(inliers)<Math.max(7,src.size()*.62))return stationary(from,to);
            double a=fit.get(0,0)[0],b=fit.get(1,0)[0],x=fit.get(0,2)[0]/SIDE,y=fit.get(1,2)[0]/SIDE;
            double scale=Math.hypot(a,b);
            if(!(scale>.88 && scale<1.14 && Math.abs(b)<.19 && Math.hypot(x,y)<.22))return null;
            // Keep points that differ from dominant motion too. Nearby doors can move faster than the background.
            var vectors=new ArrayList<BoxMotion.Vector>(src.size());
            for(int i=0;i<src.size();i++){
                var start=src.get(i);var end=dst.get(i);
                vectors.add(new BoxMotion.Vector((float)(start.x/SIDE),(float)(start.y/SIDE),
                    (float)((end.x-start.x)/SIDE),(float)((end.y-start.y)/SIDE)));
            }
            return new Flow(new Transform(a,b,x,y),java.util.Collections.unmodifiableList(vectors));
        }finally{
            corners.release();before.release();after.release();status.release();errors.release();inliers.release();
            if(fit!=null)fit.release();
        }
    }

    private static Flow stationary(Mat from,Mat to){
        if(Core.norm(from,to,Core.NORM_L1)/(SIDE*SIDE)<5)return new Flow(Transform.IDENTITY,java.util.List.of());
        // When local features disagree, only bridge the gap if the whole image yields a clear translation.
        var before=new Mat();var after=new Mat();var window=new Mat();
        try{
            from.convertTo(before,CvType.CV_32F);to.convertTo(after,CvType.CV_32F);
            Imgproc.createHanningWindow(window,new Size(SIDE,SIDE),CvType.CV_32F);
            double[] response=new double[1];
            Point move=Imgproc.phaseCorrelate(before,after,window,response);
            double x=move.x/SIDE,y=move.y/SIDE;
            if(response[0]<.55 || !(Math.hypot(x,y)<.14))return null;
            return new Flow(new Transform(1,0,x,y),java.util.List.of());
        }finally{before.release();after.release();window.release();}
    }

    @Override public void close(){if(previous!=null){previous.release();previous=null;}}
}
