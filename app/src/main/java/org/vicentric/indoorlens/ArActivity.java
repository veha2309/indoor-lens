package org.vicentric.indoorlens;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.Image;
import android.net.Uri;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.os.*;
import android.speech.tts.TextToSpeech;
import android.util.Log;
import android.view.*;
import android.widget.*;
import com.google.ar.core.*;
import com.google.ar.core.exceptions.NotYetAvailableException;
import java.nio.ByteOrder;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/** Optional, session-local AR markers. Only the detector creates object observations. */
public final class ArActivity extends Activity implements GLSurfaceView.Renderer {
    private static final int BG=0xff101917, MINT=0xffa7f0cc, INK=0xfff3faf6;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy=new AtomicBoolean();
    private final SessionLog sessionLog = new SessionLog();
    private final long logStartedAt = SystemClock.elapsedRealtime();
    private final ArBackground background=new ArBackground();
    private final List<Pin> pins=new ArrayList<>(); // GL thread only
    private List<TimedCandidate> previous=Collections.emptyList();
    private long nextScanAt, nextUiAt, nextTrackingLogAt;
    private volatile long scanReadyAt;
    private final java.util.concurrent.atomic.AtomicReference<ScanResult> pendingScan=new java.util.concurrent.atomic.AtomicReference<>();
    private volatile boolean choosingTable;
    private volatile long tabletopDeadline;
    private long finishedTabletopDeadline; // GL thread only
    private long nextTableProbeAt;
    private long nextTableLogAt;
    private long lastCameraTimestamp;
    private int setupFrames, setupTrackingFrames;
    private Button pinTableButton;
    private volatile LiveScene liveScene;
    private volatile List<LiveHit> liveVisible=Collections.emptyList();
    private volatile String scanStatus="Move sideways slowly to obtain depth";
    private volatile boolean pinsPresent;
    private long nextNameMatchAt; // analysis worker only
    private int nameMatchIndex;
    private int width=1,height=1,sensorRotation=90,doorNumber,objectNumber;
    private volatile int generation;
    private volatile boolean running;
    private boolean cameraTracking; // GL thread only
    private Pose currentPose;
    private Session session;
    private Session textureSession;
    private int geometryRotation=-1,geometryWidth,geometryHeight;
    private boolean installRequested, surfaceRunning;
    private GLSurfaceView surface;
    private MarkerOverlay overlay;
    private TextView status;
    private TextToSpeech speech;
    private boolean speechReady;
    private IndoorDetector detector; // serial worker only
    private IndoorDetector doorDetector;
    private boolean doorDetectorUnavailable;
    private DoorLibrary library; // serial worker only
    private final DoorStabilizer liveStabilizer=new DoorStabilizer(true); // analysis worker only
    private volatile List<Projection> visible=Collections.emptyList();
    private String lastStatus="";
    private long statusChangedAt;

    private record Projection(float x,float y,String label,float meters,boolean remembered) {}
    private static final class Pin {
        final Anchor anchor;
        final String kind;
        final boolean placedByTap;
        String label;
        TrackingState lastReportedState;
        long seen;
        Pin(Anchor anchor,String kind,String label,long seen,boolean placedByTap){
            this.anchor=anchor;this.kind=kind;this.label=label;this.seen=seen;this.placedByTap=placedByTap;
        }
    }
    private record LiveHit(Findings.Box box,String label,boolean held) {}
    private record TimedCandidate(ArCandidate evidence,long capturedAt) {}
    private record LiveScene(List<LiveHit> hits,Pose pose,boolean tracking,int displayRotation,long capturedAt,long shownAt) {}
    private record Measurement(String kind,String name,float[] world,float[] origin,float[] direction,
                               boolean floorEligible,int required) {}
    private record ScanResult(List<Measurement> measurements,long capturedAt,int generation) {}
    private record Snapshot(YuvFrame image,int rotation,int rawWidth,int rawHeight,Pose pose,
                            float[] focal,float[] principal,short[] depth,int depthWidth,int depthHeight,
                            float[] uv,float[] viewUv,boolean tracking,int displayRotation,long capturedAt) {}

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        trace("device=" + Build.MODEL + " android_api=" + Build.VERSION.SDK_INT);
        try {
            trace("ar_service=" + getPackageManager().getPackageInfo("com.google.ar.core",0).versionName);
        } catch (PackageManager.NameNotFoundException ignored) {
            trace("ar_service=unavailable");
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildScreen();
        speech=new TextToSpeech(this,result->runOnUiThread(()->{
            if(result!=TextToSpeech.SUCCESS || speech==null || isDestroyed())return;
            var voices=speech.getVoices();
            if(voices==null)return;
            var voice=voices.stream().filter(v->!v.isNetworkConnectionRequired()
                && v.getLocale().getLanguage().equals("en")
                && !v.getFeatures().contains("notInstalled")).findFirst();
            speechReady=voice.isPresent() && speech.setVoice(voice.get())==TextToSpeech.SUCCESS;
        }));
    }

    @Override protected void onResume() {
        super.onResume();
        try {
            if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED){
                message("Camera permission is needed. Return to the regular camera to allow it.");return;
            }
            if(session==null){
                if(ArCoreApk.getInstance().requestInstall(this,!installRequested)
                        ==ArCoreApk.InstallStatus.INSTALL_REQUESTED){installRequested=true;return;}
                session=new Session(this);
                var configs=session.getSupportedCameraConfigs(new CameraConfigFilter(session)
                    .setTargetFps(java.util.EnumSet.of(CameraConfig.TargetFps.TARGET_FPS_30)));
                // Prefer VGA to avoid requesting the extra HD CPU stream while tracking.
                var selected=configs.stream().filter(c->c.getFacingDirection()==CameraConfig.FacingDirection.BACK)
                    .min(Comparator.comparingInt(c->Math.abs(c.getImageSize().getWidth()-640))).orElse(null);
                if(selected!=null)session.setCameraConfig(selected);
                Integer orientation=getSystemService(CameraManager.class)
                    .getCameraCharacteristics(session.getCameraConfig().getCameraId())
                    .get(CameraCharacteristics.SENSOR_ORIENTATION);
                sensorRotation=orientation==null?90:orientation;
                var config=new Config(session);
                config.setDepthMode(session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
                    ?Config.DepthMode.AUTOMATIC:Config.DepthMode.DISABLED);
                config.setFocusMode(Config.FocusMode.AUTO);
                config.setPlaneFindingMode(Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL);
                config.setLightEstimationMode(Config.LightEstimationMode.DISABLED);
                session.configure(config);
                trace("cpu_image="+session.getCameraConfig().getImageSize()+" depth_mode="+config.getDepthMode());
            }
            session.resume();running=true;++generation;
            surface.onResume();surfaceRunning=true;
            message("Live detection starts immediately · move sideways to establish AR tracking");
        } catch(Exception | LinkageError e){
            Log.e("IndoorLensAR","AR start failed",e);
            trace("start_error="+e.getClass().getSimpleName());
            running=false;
            message("AR could not start. Use the regular camera or update Google Play Services for AR.");
        }
    }

    @Override protected void onPause() {
        running=false;++generation;
        setChoosingTable(false);
        if(surfaceRunning){surface.onPause();surfaceRunning=false;}
        previous=Collections.emptyList();cameraTracking=false;
        if(session!=null)session.pause();
        if(speech!=null)speech.stop();
        visible=Collections.emptyList();liveVisible=Collections.emptyList();liveScene=null;pendingScan.set(null);overlay.invalidate();
        super.onPause();
    }

    @Override protected void onDestroy() {
        // onPause has stopped the renderer; no GL work can race session teardown.
        for(var pin:pins)pin.anchor.detach();pins.clear();
        if(session!=null){session.close();session=null;}
        worker.execute(()->{
            if(detector!=null)try{detector.close();}catch(Exception e){Log.w("IndoorLensAR","Detector close",e);}
            if(doorDetector!=null)try{doorDetector.close();}catch(Exception e){Log.w("IndoorLensAR","Door detector close",e);}
            if(library!=null)library.close();
        });
        worker.shutdown();
        if(speech!=null){speech.shutdown();speech=null;}
        super.onDestroy();
    }

    @Override public void onSurfaceCreated(GL10 gl,EGLConfig config){
        textureSession=null;geometryRotation=-1;
        try{background.create();}catch(RuntimeException e){failRenderer(e);}
    }
    @Override public void onSurfaceChanged(GL10 gl,int w,int h){width=w;height=h;}

    @Override public void onDrawFrame(GL10 gl){
        GLES20.glViewport(0,0,width,height);
        GLES20.glClearColor(.03f,.05f,.04f,1);GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        if(!running || session==null)return;
        try{
            int rotation=getWindowManager().getDefaultDisplay().getRotation();
            if(textureSession!=session){
                session.setCameraTextureName(background.texture());textureSession=session;geometryRotation=-1;
            }
            boolean geometryChanged=rotation!=geometryRotation || width!=geometryWidth || height!=geometryHeight;
            if(geometryChanged){
                session.setDisplayGeometry(rotation,width,height);
                geometryRotation=rotation;geometryWidth=width;geometryHeight=height;
            }
            Frame frame=session.update();
            background.draw(frame,geometryChanged);
            long now=SystemClock.elapsedRealtime();
            long timestamp=frame.getTimestamp();
            boolean freshFrame=timestamp!=0 && timestamp!=lastCameraTimestamp;
            lastCameraTimestamp=timestamp;
            cameraTracking=frame.getCamera().getTrackingState()==TrackingState.TRACKING;
            currentPose=frame.getCamera().getPose();
            if(choosingTable){
                if(freshFrame){setupFrames++;if(cameraTracking)setupTrackingFrames++;}
                if(freshFrame || now>=tabletopDeadline) scanTabletop(frame, now);
            }else{setupFrames=setupTrackingFrames=0;}
            // Detection does not depend on SLAM or a depth image being available.
            if(freshFrame && !choosingTable && now>=Math.max(nextScanAt,scanReadyAt) && busy.compareAndSet(false,true)){
                nextScanAt=now+200;
                try{
                    Snapshot snapshot=capture(frame,rotation,now);
                    int token=generation;
                    worker.execute(()->detect(snapshot,token));
                }catch(NotYetAvailableException e){busy.set(false);nextScanAt=now+100;}
                catch(Exception e){busy.set(false);throw e;}
            }
            if(!cameraTracking){
                String reason=switch(frame.getCamera().getTrackingFailureReason()){
                    case INSUFFICIENT_LIGHT -> "more light needed";
                    case EXCESSIVE_MOTION -> "move the phone more slowly";
                    case INSUFFICIENT_FEATURES -> "include the frame, floor and textured surroundings";
                    default -> "move sideways slowly in a well-lit area";
                };
                updateOverlay(Collections.emptyList(),"Live detection · AR paused: "+reason,now);
                if(now>=nextTrackingLogAt){nextTrackingLogAt=now+3000;
                    trace("tracking=paused reason="+frame.getCamera().getTrackingFailureReason());}
                return;
            }
            if(freshFrame && !choosingTable) processScan(frame,now);
            var camera=frame.getCamera();
            var projected=new ArrayList<Projection>();
            float[] view=new float[16],projection=new float[16],vp=new float[16];
            camera.getViewMatrix(view,0);camera.getProjectionMatrix(projection,0,.1f,30f);
            android.opengl.Matrix.multiplyMM(vp,0,projection,0,view,0);
            var iterator=pins.iterator();
            while(iterator.hasNext()){
                var pin=iterator.next();
                var state=pin.anchor.getTrackingState();
                if(pin.placedByTap && state!=pin.lastReportedState){
                    trace("table_tap_anchor_state="+state);
                    pin.lastReportedState=state;
                }
                if((!pin.placedByTap && now-pin.seen>120000) || state==TrackingState.STOPPED){
                    pin.anchor.detach();iterator.remove();continue;
                }
                if(state!=TrackingState.TRACKING)continue;
                float[] position=pin.anchor.getPose().getTranslation();
                float[] clip=new float[4];
                android.opengl.Matrix.multiplyMV(clip,0,vp,0,new float[]{position[0],position[1],position[2],1},0);
                if(clip[3]<=0)continue;
                float x=(clip[0]/clip[3]+1)/2,y=(1-clip[1]/clip[3])/2;
                if(x<0 || x>1 || y<0 || y>1)continue;
                projected.add(new Projection(x,y,pin.label,
                    ArGeometry.distance(position,camera.getPose().getTranslation()),!pin.placedByTap && now-pin.seen>4000));
            }
            pinsPresent=!pins.isEmpty();
            updateOverlay(projected,pins.isEmpty()?scanStatus
                :pins.size()+" pinned · dim markers are remembered positions",now);
        }catch(Exception e){failRenderer(e);}
    }

    private Snapshot capture(Frame frame,int displayRotation,long now)throws Exception {
        long started=SystemClock.elapsedRealtime();
        try(Image image=frame.acquireCameraImage()){
            int w=image.getWidth(),h=image.getHeight(),dw=0,dh=0;
            float[] uv=new float[6],viewUv=new float[6];
            float[] corners={0,0,w,0,0,h};
            frame.transformCoordinates2d(Coordinates2d.IMAGE_PIXELS,corners,Coordinates2d.TEXTURE_NORMALIZED,uv);
            frame.transformCoordinates2d(Coordinates2d.IMAGE_PIXELS,corners,Coordinates2d.VIEW_NORMALIZED,viewUv);
            short[] distances=new short[0];
            if(cameraTracking && session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)){
                try(Image depth=frame.acquireDepthImage16Bits()){
                    dw=depth.getWidth();dh=depth.getHeight();distances=new short[dw*dh];
                    var plane=depth.getPlanes()[0];var bytes=plane.getBuffer().order(ByteOrder.nativeOrder());
                    for(int y=0;y<dh;y++)for(int x=0;x<dw;x++)
                        distances[y*dw+x]=bytes.getShort(y*plane.getRowStride()+x*plane.getPixelStride());
                }catch(NotYetAvailableException ignored){ /* live detection and plane hits remain available */ }
            }
            int rotation=(sensorRotation-displayRotation*90+360)%360;
            var intrinsics=frame.getCamera().getImageIntrinsics();
            var snapshot=new Snapshot(YuvFrame.copy(image),rotation,w,h,frame.getCamera().getPose(),
                intrinsics.getFocalLength(),intrinsics.getPrincipalPoint(),distances,dw,dh,uv,viewUv,
                cameraTracking,displayRotation,now);
            trace("scan="+now+" capture_ms="+(SystemClock.elapsedRealtime()-started)
                +" tracking="+cameraTracking+" depth="+dw+"x"+dh+" rotation="+rotation);
            return snapshot;
        }
    }

    private void detect(Snapshot snapshot,int token){
        long started=SystemClock.elapsedRealtime();Bitmap photo=null;
        try{
            if(token!=generation)return;
            photo=snapshot.image().bitmap();
            if(snapshot.rotation()!=0){
                var matrix=new android.graphics.Matrix();matrix.postRotate(snapshot.rotation());
                Bitmap rotated=Bitmap.createBitmap(photo,0,0,photo.getWidth(),photo.getHeight(),matrix,true);
                if(rotated!=photo)photo.recycle();photo=rotated;
            }
            if(detector==null)detector=new IndoorDetector(this,"indoor_detector.onnx",640);
            var hits=detectVisibleObjects(snapshot,photo);
            var live=new ArrayList<LiveHit>();
            var stable=liveStabilizer.update(new Findings.Scene(hits,Collections.emptyList(),true,false),
                CameraScanner.lumaThumbnail(photo),snapshot.capturedAt());
            for(var hit:stable.objects())live.add(new LiveHit(ArGeometry.viewBox(hit.box(),snapshot.rotation(),snapshot.viewUv()),
                hit.displayLabel()+(hit.held()?" · last seen":" · live"),hit.held()));
            if(token!=generation)return;
            long objectsReady=SystemClock.elapsedRealtime();
            liveScene=new LiveScene(List.copyOf(live),snapshot.pose(),snapshot.tracking(),snapshot.displayRotation(),
                snapshot.capturedAt(),objectsReady);
            var measurements=new ArrayList<Measurement>();
            int eligible=0;
            if(snapshot.tracking()){
                var doors=hits.stream().filter(Findings.ObjectHit::isDoor).collect(java.util.stream.Collectors.toList());
                Findings.ObjectHit nameTarget=null;
                // Pin first. Saved-name matching must not delay the initial AR confirmations.
                if(pinsPresent && !doors.isEmpty() && SystemClock.elapsedRealtime()>=nextNameMatchAt){
                    nextNameMatchAt=SystemClock.elapsedRealtime()+3000;
                    nameTarget=doors.get(nameMatchIndex++%doors.size());
                    if(library==null)library=new DoorLibrary(this);
                }
                for(var hit:hits){
                    int required=ArCandidate.requiredObservations(hit);
                    if(required==0){
                        trace(String.format(Locale.ROOT,"scan=%d class=%s confidence=%.3f placement=below_confidence_gate",
                            snapshot.capturedAt(),hit.label(),hit.score()));
                        continue;
                    }
                    eligible++;
                    boolean floorEligible=hit.isDoor() && hit.box().bottom()<.98f
                        && ArGeometry.viewBox(hit.box(),snapshot.rotation(),snapshot.viewUv()).bottom()<.98f;
                    if(hit.isDoor() && !floorEligible){
                        trace("scan="+snapshot.capturedAt()+" door_skipped=threshold_outside_view");
                        continue;
                    }
                    float[] point=worldPoint(snapshot,hit.box(),hit.isDoor());
                    float[] raw=placementPixel(snapshot,hit.box(),floorEligible);
                    float[] local=ArGeometry.cameraPoint(raw[0]*snapshot.rawWidth(),raw[1]*snapshot.rawHeight(),
                        1,snapshot.focal(),snapshot.principal());
                    if(local==null)continue;
                    String name="";
                    if(hit==nameTarget){
                        int w=photo.getWidth(),h=photo.getHeight();
                        int left=Math.max(0,(int)(hit.box().left()*w)),top=Math.max(0,(int)(hit.box().top()*h));
                        int right=Math.min(w,(int)Math.ceil(hit.box().right()*w));
                        int bottom=Math.min(h,(int)Math.ceil(hit.box().bottom()*h));
                        Bitmap crop=Bitmap.createBitmap(photo,left,top,right-left,bottom-top);
                        try{name=library.recognize(crop);}finally{if(crop!=photo)crop.recycle();}
                    }
                    measurements.add(new Measurement(hit.label(),name,point,snapshot.pose().getTranslation(),
                        snapshot.pose().rotateVector(local),floorEligible,required));
                    trace(String.format(Locale.ROOT,"scan=%d class=%s confidence=%.3f depth_position=%s floor_ray=%s required=%d",
                        snapshot.capturedAt(),hit.label(),hit.score(),point!=null,floorEligible,required));
                }
                if(token==generation)pendingScan.set(new ScanResult(List.copyOf(measurements),snapshot.capturedAt(),token));
            }
            scanStatus=eligible==0?"Live detection · waiting for a clear object to pin"
                :"Live detection · confirming positions using depth or a tracked surface";
            trace("scan="+snapshot.capturedAt()
                +" objects_ms="+(objectsReady-started)+" scan_ms="+(SystemClock.elapsedRealtime()-started)
                +" detections="+hits.size()+" doors="+hits.stream().filter(Findings.ObjectHit::isDoor).count()
                +" eligible="+eligible+" measurements="+measurements.size());
        }catch(Exception | LinkageError e){
            Log.e("IndoorLensAR","AR detection failed",e);
            trace("detection_error="+e.getClass().getSimpleName());
            scanStatus="Detection unavailable · return to the regular camera and retry";
        }finally{
            if(photo!=null)photo.recycle();
            long finished=SystemClock.elapsedRealtime();
            var power=getSystemService(PowerManager.class);
            int thermal=Build.VERSION.SDK_INT>=29?power.getCurrentThermalStatus():0;
            scanReadyAt=ScanCadence.nextReady(snapshot.capturedAt(),finished,thermal,power.isPowerSaveMode(),true);
            trace("scan="+snapshot.capturedAt()+" thermal="+thermal+" next_interval_ms="+(scanReadyAt-snapshot.capturedAt()));
            busy.set(false);
        }
    }

    private List<Findings.ObjectHit> detectVisibleObjects(Snapshot snapshot,Bitmap photo)throws Exception {
        var bounds=ArGeometry.visibleImageBox(snapshot.rotation(),snapshot.viewUv());
        int w=photo.getWidth(),h=photo.getHeight();
        int left=(int)(bounds.left()*w),top=(int)(bounds.top()*h);
        int right=Math.min(w,(int)Math.ceil(bounds.right()*w)),bottom=Math.min(h,(int)Math.ceil(bounds.bottom()*h));
        if(right<=left || bottom<=top)return Collections.emptyList();
        Bitmap input=Bitmap.createBitmap(photo,left,top,right-left,bottom-top);
        try{
            var hits=detector.detect(input);
            int doors=(int)hits.stream().filter(Findings.ObjectHit::isDoor).count();
            // Keep one inexpensive recovery pass for a missed door at moderate heat.
            var power=getSystemService(PowerManager.class);
            boolean severe=Build.VERSION.SDK_INT>=29 && power.getCurrentThermalStatus()>=PowerManager.THERMAL_STATUS_SEVERE;
            if(!doorDetectorUnavailable && !severe && !power.isPowerSaveMode() && doors<(reducedRate()?1:2)){
                try{
                    if(doorDetector==null)doorDetector=new IndoorDetector(this,"door_detector.onnx",320);
                    hits=Findings.withDoorDetections(hits,doorDetector.detectDoors(input));
                }catch(Exception | LinkageError e){
                    doorDetectorUnavailable=true;
                    Log.w("IndoorLensAR","Optional door detector unavailable",e);
                    trace("door_detector_error="+e.getClass().getSimpleName());
                }
            }
            var results=new ArrayList<Findings.ObjectHit>();
            for(var hit:hits){
                var b=hit.box();
                var full=new Findings.Box((left+b.left()*input.getWidth())/w,(top+b.top()*input.getHeight())/h,
                    (left+b.right()*input.getWidth())/w,(top+b.bottom()*input.getHeight())/h);
                results.add(new Findings.ObjectHit(hit.label(),hit.score(),full,hit.held(),hit.tentative()));
            }
            return results;
        }finally{if(input!=photo)input.recycle();}
    }

    private void processScan(Frame frame,long now){
        var result=pendingScan.getAndSet(null);
        if(result==null || result.generation()!=generation)return;
        if(now-result.capturedAt()>2500){trace("scan="+result.capturedAt()+" placement=stale");return;}
        var observations=new ArrayList<ArCandidate>();int surfaceHits=0;
        for(var measurement:result.measurements()){
            float[] world=measurement.world();
            if(world==null){
                // This ray belongs to the captured camera pose, not the later inference-completion pose.
                for(var hit:frame.hitTest(measurement.origin(),0,measurement.direction(),0)){
                    var trackable=hit.getTrackable();
                    var position=hit.getHitPose().getTranslation();
                    float belowCamera=measurement.origin()[1]-position[1];
                    boolean floor=measurement.floorEligible() && trackable instanceof Plane floorPlane
                        && floorPlane.getType()==Plane.Type.HORIZONTAL_UPWARD_FACING
                        && belowCamera>=.65f && belowCamera<=2.1f;
                    boolean valid=trackable.getTrackingState()==TrackingState.TRACKING
                        && (trackable instanceof DepthPoint || (trackable instanceof Plane plane
                        && plane.isPoseInPolygon(hit.getHitPose())
                        && (!measurement.kind().equals("Door") || plane.getType()==Plane.Type.VERTICAL || floor)));
                    float distance=ArGeometry.distance(position,measurement.origin());
                    if(valid && distance>=.3f && distance<=7f){
                        world=position;surfaceHits++;
                        trace("scan="+result.capturedAt()+" class="+measurement.kind()
                            +" placement="+(floor?"threshold_floor":trackable instanceof Plane?"plane":"depth_hit"));
                        break;
                    }
                }
            }
            if(world!=null)observations.add(new ArCandidate(measurement.kind(),measurement.name(),world,1,measurement.required()));
            else trace("scan="+result.capturedAt()+" class="+measurement.kind()+" placement=no_usable_surface");
        }
        accept(observations,result.capturedAt());
        // Names change the caption only, after geometry has independently supplied a pin.
        for(var measurement:result.measurements())if(!measurement.name().isEmpty()){
            for(var pin:pins)if(pin.kind.equals(measurement.kind())
                    && pin.anchor.getTrackingState()==TrackingState.TRACKING){
                for(var observation:observations)if(observation.kind().equals(pin.kind)
                        && observation.savedName().equals(measurement.name())
                        && ArGeometry.distance(pin.anchor.getPose().getTranslation(),observation.world())<.3f)
                    pin.label=measurement.name();
            }
        }
        trace("scan="+result.capturedAt()+" placed_candidates="+observations.size()+" surface_hits="+surfaceHits
            +" pins="+pins.size());
        if(observations.isEmpty() && !result.measurements().isEmpty())
            scanStatus="Objects detected · move sideways to map their surface before pinning";
    }

    private void scanTabletop(Frame frame, long now) {
        if (finishedTabletopDeadline == tabletopDeadline) return;
        if (now >= tabletopDeadline) {
            finishTabletopScan("timeout", "No tabletop surface measured. You can use the regular camera for the demo.");
            return;
        }
        if (now < nextTableProbeAt) return;
        nextTableProbeAt = now + 120;
        if (busy.get() || !cameraTracking) return;

        float x = width / 2f, y = height / 2f;
        for (var hit : frame.hitTest(x, y)) {
            if (!isTableSurface(hit)) continue;
            var trackable = hit.getTrackable();
            String source = trackable instanceof Plane ? "plane"
                : trackable instanceof DepthPoint ? "depth_hit" : "feature_point";
            anchorTable(hit.getHitPose(), hit, source, now);
            return;
        }
        Pose measured = tableDepthAt(frame, x, y, now >= nextTableLogAt);
        if (measured != null) {
            anchorTable(measured, null, "depth_patch", now);
            return;
        }
        if (now >= nextTableLogAt) {
            nextTableLogAt = now + 2000;
            trace("tabletop_scan camera_frames=" + setupFrames + " tracked_frames=" + setupTrackingFrames);
            setupFrames = setupTrackingFrames = 0;
        }
    }

    private void finishTabletopScan(String code, String feedback) {
        int token = generation;
        long deadline = tabletopDeadline;
        finishedTabletopDeadline = deadline;
        trace("tabletop_scan=" + code);
        runOnUiThread(() -> {
            if (!running || token != generation || !choosingTable || deadline != tabletopDeadline) return;
            setChoosingTable(false);
            message(feedback);
            Toast.makeText(this, feedback, Toast.LENGTH_SHORT).show();
        });
    }

    private static boolean isTableSurface(HitResult hit) {
        var trackable = hit.getTrackable();
        if (trackable.getTrackingState() != TrackingState.TRACKING
                || hit.getDistance() < .3f || hit.getDistance() > 4f) return false;
        if(trackable instanceof com.google.ar.core.Point point){
            if(point.getOrientationMode()!=com.google.ar.core.Point.OrientationMode.ESTIMATED_SURFACE_NORMAL)return false;
            return hit.getHitPose().getYAxis()[1] >= .92f;
        }
        return trackable instanceof DepthPoint || (trackable instanceof Plane plane
            && plane.getType() == Plane.Type.HORIZONTAL_UPWARD_FACING
            && plane.isPoseInPolygon(hit.getHitPose()));
    }

    private Pose tableDepthAt(Frame frame, float x, float y, boolean report) {
        if (!session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
            if(report) trace("table_depth=unsupported");
            return null;
        }
        try (Image depth = frame.acquireDepthImage16Bits()) {
            float[] tap = {x,y}, uv = new float[2], pixel = new float[2];
            frame.transformCoordinates2d(Coordinates2d.VIEW, tap, Coordinates2d.TEXTURE_NORMALIZED, uv);
            if (!(uv[0] >= 0 && uv[0] < 1 && uv[1] >= 0 && uv[1] < 1)) {
                if(report) trace("table_depth=outside_image");
                return null;
            }
            int cx = (int)(uv[0]*depth.getWidth()), cy = (int)(uv[1]*depth.getHeight());
            var plane = depth.getPlanes()[0];
            var bytes = plane.getBuffer().order(ByteOrder.LITTLE_ENDIAN);
            int[] samples = new int[25];
            int count = 0;
            for (int py = Math.max(0,cy-2); py <= Math.min(depth.getHeight()-1,cy+2); py++) {
                for (int px = Math.max(0,cx-2); px <= Math.min(depth.getWidth()-1,cx+2); px++) {
                    int index = py*plane.getRowStride()+px*plane.getPixelStride();
                    int mm = Short.toUnsignedInt(bytes.getShort(index));
                    if (mm >= 300 && mm <= 4000) samples[count++] = mm;
                }
            }
            float meters = ArGeometry.tablePatchDepth(samples,count);
            if(report) trace("table_depth_patch_samples=" + count + " accepted=" + Float.isFinite(meters));
            if (!Float.isFinite(meters)) return null;
            frame.transformCoordinates2d(Coordinates2d.VIEW, tap, Coordinates2d.IMAGE_PIXELS, pixel);
            var intrinsics = frame.getCamera().getImageIntrinsics();
            var local = ArGeometry.cameraPoint(pixel[0],pixel[1],meters,
                intrinsics.getFocalLength(),intrinsics.getPrincipalPoint());
            if (local == null || ArGeometry.distance(local,new float[3]) > 4f) return null;
            float[] world = currentPose.transformPoint(local);
            return Pose.makeTranslation(world[0],world[1],world[2]);
        } catch (NotYetAvailableException e) {
            if(report) trace("table_depth=not_ready");
            return null;
        }
    }

    private void anchorTable(Pose pose, HitResult hit, String source, long now) {
        var position = pose.getTranslation();
        for (var pin : pins) {
            if (pin.kind.equals("Table") && pin.anchor.getTrackingState() == TrackingState.TRACKING
                    && ArGeometry.distance(position,pin.anchor.getPose().getTranslation()) < .3f) {
                pin.seen = now;
                finishTabletopScan("existing_pin",pin.label + " is already pinned here.");
                return;
            }
        }
        if (pins.size() >= 8) {
            finishTabletopScan("pin_limit","Clear pins before adding another table.");
            return;
        }
        try {
            Anchor anchor = hit == null ? session.createAnchor(pose) : hit.createAnchor();
            String label = "Table " + ++objectNumber;
            pins.add(new Pin(anchor,"Table",label,now,true));
            finishTabletopScan("anchored_" + source,label + " pinned.");
        } catch (com.google.ar.core.exceptions.NotTrackingException
                | com.google.ar.core.exceptions.ResourceExhaustedException
                | com.google.ar.core.exceptions.DeadlineExceededException e) {
            trace("tabletop_anchor_retry=" + e.getClass().getSimpleName());
        }
    }

    private void setChoosingTable(boolean choosing) {
        if (choosing) tabletopDeadline = SystemClock.elapsedRealtime() + 5000;
        choosingTable = choosing;
        if (choosing) trace("tabletop_scan_started");
        if (pinTableButton != null) pinTableButton.setText(choosing ? "Cancel scan" : "Scan table");
        if (overlay != null) overlay.invalidate();
    }

    private float[] worldPoint(Snapshot snapshot,Findings.Box box,boolean door){
        if(snapshot.depthWidth()==0)return null;
        float[] center=ArGeometry.rawPoint(box.x(),box.y(),snapshot.rotation());
        float depth=sampleDepth(snapshot,center);
        if(door && !Float.isFinite(depth)){
            // A glass panel's center can lack depth while the surrounding panel has valid samples.
            float[] nearby=new float[4];int count=0;
            for(float x:new float[]{.16f,.84f})for(float y:new float[]{.35f,.65f}){
                float sample=sampleDepth(snapshot,ArGeometry.rawPoint(box.left()+box.width()*x,
                    box.top()+box.height()*y,snapshot.rotation()));
                if(Float.isFinite(sample))nearby[count++]=sample;
            }
            depth=ArGeometry.agreeingDepth(nearby,count);
        }
        float[] target=placementPixel(snapshot,box,door);
        float[] local=ArGeometry.cameraPoint(target[0]*snapshot.rawWidth(),target[1]*snapshot.rawHeight(),
            depth,snapshot.focal(),snapshot.principal());
        return local==null?null:snapshot.pose().transformPoint(local);
    }

    private static float[] placementPixel(Snapshot snapshot,Findings.Box box,boolean threshold){
        return ArGeometry.rawPoint(box.x(),threshold?box.bottom():box.y(),snapshot.rotation());
    }

    private float sampleDepth(Snapshot snapshot,float[] raw){
        float u=snapshot.uv()[0]+raw[0]*(snapshot.uv()[2]-snapshot.uv()[0])
            +raw[1]*(snapshot.uv()[4]-snapshot.uv()[0]);
        float v=snapshot.uv()[1]+raw[0]*(snapshot.uv()[3]-snapshot.uv()[1])
            +raw[1]*(snapshot.uv()[5]-snapshot.uv()[1]);
        if(u<0 || u>=1 || v<0 || v>=1)return Float.NaN;
        int x=(int)(u*snapshot.depthWidth()),y=(int)(v*snapshot.depthHeight());
        int[] values=new int[25];int count=0;
        for(int dy=-2;dy<=2;dy++)for(int dx=-2;dx<=2;dx++){
            int px=x+dx,py=y+dy;
            if(px<0 || px>=snapshot.depthWidth() || py<0 || py>=snapshot.depthHeight())continue;
            int value=Short.toUnsignedInt(snapshot.depth()[py*snapshot.depthWidth()+px]);
            if(value>=300 && value<=7000)values[count++]=value;
        }
        if(count<13)return Float.NaN;
        Arrays.sort(values,0,count);float depth=values[count/2]/1000f;
        if(values[count*3/4]-values[count/4]>Math.max(250,depth*150))return Float.NaN;
        return depth;
    }

    private void accept(List<ArCandidate> observations,long capturedAt){
        long now=SystemClock.elapsedRealtime();
        if(!cameraTracking || now-capturedAt>2500)return;
        var unmatched=new ArrayList<TimedCandidate>();
        for(var candidate:previous)if(capturedAt-candidate.capturedAt()<=5000)unmatched.add(candidate);
        var used=new HashSet<Pin>();
        var pending=new ArrayList<TimedCandidate>();
        for(var found:observations){
            var existing=pins.stream().filter(p->!used.contains(p) && p.kind.equals(found.kind())
                && p.anchor.getTrackingState()==TrackingState.TRACKING
                && ArGeometry.distance(p.anchor.getPose().getTranslation(),found.world())<.45f)
                .min(Comparator.comparingDouble(p->ArGeometry.distance(p.anchor.getPose().getTranslation(),found.world())));
            if(existing.isPresent()){existing.get().seen=now;used.add(existing.get());continue;}
            if(pins.size()>=8)continue;
            var prior=unmatched.stream().filter(p->found.matches(p.evidence(),capturedAt-p.capturedAt()))
                .min(Comparator.comparingDouble(p->ArGeometry.distance(p.evidence().world(),found.world())));
            if(prior.isEmpty()){
                pending.add(new TimedCandidate(found,capturedAt));
                double nearest=unmatched.stream().filter(p->p.evidence().kind().equals(found.kind()))
                    .mapToDouble(p->ArGeometry.distance(p.evidence().world(),found.world())).min().orElse(-1);
                trace(String.format(Locale.ROOT,"scan=%d class=%s confirmation=1/%d nearest_prior_delta_m=%.2f",
                    capturedAt,found.kind(),found.required(),nearest));
                continue;
            }
            unmatched.remove(prior.get());
            var evidence=found.continueFrom(prior.get().evidence(),capturedAt-prior.get().capturedAt());
            trace("scan="+capturedAt+" class="+found.kind()+" confirmation="+evidence.confirmations()+"/"+evidence.required());
            if(!evidence.confirmed()){pending.add(new TimedCandidate(evidence,capturedAt));continue;}
            float[] a=prior.get().evidence().world(),b=found.world();
            Pose pose=Pose.makeTranslation((a[0]+b[0])/2,(a[1]+b[1])/2,(a[2]+b[2])/2);
            String label=!found.savedName().isEmpty()?found.savedName():found.kind()+" "+
                (found.kind().equals("Door")?++doorNumber:++objectNumber);
            Anchor anchor;
            try{anchor=session.createAnchor(pose);}
            catch(com.google.ar.core.exceptions.NotTrackingException | com.google.ar.core.exceptions.ResourceExhaustedException e){
                trace("anchor_error="+e.getClass().getSimpleName());
                pending.add(new TimedCandidate(evidence,capturedAt));
                continue;
            }
            var pin=new Pin(anchor,found.kind(),label,now,false);
            pins.add(pin);used.add(pin);
            trace("anchor_created="+found.kind());
        }
        // A scan that sees a different object should not erase this door's evidence.
        unmatched.sort(Comparator.comparingLong(TimedCandidate::capturedAt).reversed());
        pending.addAll(unmatched.subList(0,Math.min(unmatched.size(),Math.max(0,24-pending.size()))));
        previous=pending;
    }

    private void updateOverlay(List<Projection> projections,String text,long now){
        if(now<nextUiAt)return;nextUiAt=now+50;
        List<Projection> result=List.copyOf(projections);
        var latest=liveScene;
        List<LiveHit> live=Collections.emptyList();
        if(latest!=null && latest.displayRotation()==geometryRotation && now-latest.shownAt()<1650
                && now-latest.capturedAt()<3000){
            boolean steady=true;
            if(latest.tracking() && cameraTracking){
                float[] a=latest.pose().getRotationQuaternion(),b=currentPose.getRotationQuaternion();
                float dot=Math.abs(a[0]*b[0]+a[1]*b[1]+a[2]*b[2]+a[3]*b[3]);
                steady=dot>.99f && ArGeometry.distance(latest.pose().getTranslation(),currentPose.getTranslation())<.15f;
            }
            if(steady)live=latest.hits();
        }
        List<LiveHit> detections=live;
        runOnUiThread(()->{if(!running)return;visible=result;liveVisible=detections;overlay.invalidate();
            // Tracking can fluctuate frame to frame; hide markers immediately but keep text readable.
            if(!choosingTable && !text.equals(lastStatus) && now-statusChangedAt>=1000){
                lastStatus=text;statusChangedAt=now;status.setText(text);}});
    }
    private void failRenderer(Exception e){
        Log.e("IndoorLensAR","AR rendering failed",e);running=false;
        trace("render_error="+e.getClass().getSimpleName());
        runOnUiThread(()->{visible=Collections.emptyList();overlay.invalidate();
            message("AR tracking stopped. Return to the regular camera and retry.");});
    }

    private void trace(String event){
        sessionLog.add(SystemClock.elapsedRealtime()-logStartedAt,event);
        Log.d("IndoorLensAR",event);
    }

    private void shareArLogs(){
        String report="Indoor Lens AR diagnostics\n"+sessionLog.snapshot();
        try{
            var folder=new java.io.File(getCacheDir(),"ar-logs");
            if(!folder.isDirectory() && !folder.mkdirs())throw new java.io.IOException("Cannot create log cache");
            var file=new java.io.File(folder,"indoor-lens-ar-log.txt");
            try(var out=new java.io.FileOutputStream(file)){
                out.write(report.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            var uri=androidx.core.content.FileProvider.getUriForFile(this,getPackageName()+".arlogs",file);
            var intent=new Intent(Intent.ACTION_SEND).setType("text/plain");
            intent.putExtra(Intent.EXTRA_STREAM,uri);
            intent.setClipData(android.content.ClipData.newRawUri("Indoor Lens AR logs",uri));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(intent,"Share AR logs"));
        }catch(Exception e){
            Log.w("IndoorLensAR","Could not attach the AR log",e);
            var intent=new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,report);
            startActivity(Intent.createChooser(intent,"Share AR logs"));
        }
    }
    private void message(String text){lastStatus=text;statusChangedAt=SystemClock.elapsedRealtime();status.setText(text);}
    private boolean reducedRate(){
        var power=getSystemService(PowerManager.class);
        return power.isPowerSaveMode() || (Build.VERSION.SDK_INT>=29
            && power.getCurrentThermalStatus()>=PowerManager.THERMAL_STATUS_MODERATE);
    }

    private void buildScreen(){
        var root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);root.setBackgroundColor(BG);
        root.setPadding(dp(12),dp(8),dp(12),dp(8));
        root.setOnApplyWindowInsetsListener((v,insets)->{
            if(Build.VERSION.SDK_INT>=35){var bars=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
                v.setPadding(dp(12)+bars.left,dp(8)+bars.top,dp(12)+bars.right,dp(8)+bars.bottom);}
            return insets;
        });setContentView(root);
        var title=new TextView(this);title.setText("Indoor Lens · AR");title.setTextSize(23);title.setTextColor(INK);
        title.setPadding(0,0,0,dp(8));
        var header=new LinearLayout(this);header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        var share=new Button(this);share.setAllCaps(false);share.setText("Share AR logs");
        share.setOnClickListener(v->shareArLogs());header.addView(share);root.addView(header);
        var viewport=new FrameLayout(this);
        surface=new GLSurfaceView(this);surface.setEGLContextClientVersion(2);surface.setPreserveEGLContextOnPause(true);
        surface.setRenderer(this);viewport.addView(surface,new FrameLayout.LayoutParams(-1,-1));
        overlay=new MarkerOverlay();viewport.addView(overlay,new FrameLayout.LayoutParams(-1,-1));
        root.addView(viewport,new LinearLayout.LayoutParams(-1,0,1));
        status=new TextView(this);status.setTextSize(14);status.setTextColor(MINT);
        status.setPadding(0,dp(10),0,dp(8));status.setMinHeight(dp(56));root.addView(status);
        var controls=new LinearLayout(this);
        addButton(controls,"Camera",()->finish());
        pinTableButton = addButton(controls, "Scan table", () -> {
            if (!running) return;
            setChoosingTable(!choosingTable);
            if (choosingTable) message("Aim the center marker at the tabletop. Scanning for up to 5 seconds.");
        });
        addButton(controls,"Clear pins",()->surface.queueEvent(()->{
            for(var pin:pins)pin.anchor.detach();pins.clear();pinsPresent=false;
            previous=Collections.emptyList();pendingScan.set(null);doorNumber=objectNumber=0;
        }));
        addButton(controls,"Read aloud",()->{
            if(!speechReady){Toast.makeText(this,"Install an offline English voice.",Toast.LENGTH_SHORT).show();return;}
            var spoken=new ArrayList<String>();
            for(var p:visible)spoken.add(p.label()+(p.remembered()?", remembered position, ":", ")
                +String.format(Locale.ENGLISH,"%.1f meters",p.meters()));
            if(spoken.isEmpty())for(var hit:liveVisible)
                spoken.add(hit.label().replace(" · live","")+" detected. AR position not pinned yet");
            speech.speak(spoken.isEmpty()?"No tracked markers in view.":String.join(". ",spoken),
                TextToSpeech.QUEUE_FLUSH,null,"ar");
        });root.addView(controls);
        var notice=new TextView(this);notice.setTextSize(11);notice.setTextColor(0xffb5c8bf);
        notice.setText(android.text.Html.fromHtml("This application runs on Google Play Services for AR (ARCore), "
            +"which is provided by Google and governed by the <a href=\"https://policies.google.com/privacy\">Google Privacy Policy</a>.",0));
        notice.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());notice.setLinkTextColor(MINT);
        notice.setPadding(0,dp(6),0,0);root.addView(notice);
    }
    private Button addButton(LinearLayout controls,String text,Runnable action){
        var button=new Button(this);button.setAllCaps(false);button.setText(text);button.setTextSize(12);
        button.setTextColor(BG);button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(MINT));
        button.setOnClickListener(v->action.run());controls.addView(button,new LinearLayout.LayoutParams(0,dp(52),1));
        return button;
    }
    private int dp(float value){return Math.round(value*getResources().getDisplayMetrics().density);}
    private final class MarkerOverlay extends View {
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        MarkerOverlay(){super(ArActivity.this);setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);}
        @Override protected void onDraw(Canvas canvas){
            if (choosingTable) {
                float x = getWidth()/2f, y = getHeight()/2f;
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(2));
                paint.setColor(0xffffdd99);
                paint.setShadowLayer(dp(2),0,dp(1),Color.BLACK);
                canvas.drawCircle(x,y,dp(12),paint);
                canvas.drawLine(x-dp(4),y,x+dp(4),y,paint);
                canvas.drawLine(x,y-dp(4),x,y+dp(4),paint);
                paint.clearShadowLayer();
                paint.setStyle(Paint.Style.FILL);
                return;
            }
            // Live bounds are detector results, never presented as world-anchored positions.
            for(var hit:liveVisible){
                var b=hit.box();
                if(b.width()<=0 || b.height()<=0)continue;
                float left=b.left()*getWidth(),top=b.top()*getHeight();
                float right=b.right()*getWidth(),bottom=b.bottom()*getHeight();
                float corner=Math.min(dp(14),Math.min(right-left,bottom-top)/4);
                paint.setColor(hit.held()?0x77a7f0cc:0xbba7f0cc);paint.setStrokeWidth(dp(.8f));paint.setStyle(Paint.Style.STROKE);
                for(float x:new float[]{left,right})for(float y:new float[]{top,bottom}){
                    canvas.drawLine(x,y,x+(x==left?corner:-corner),y,paint);
                    canvas.drawLine(x,y,x,y+(y==top?corner:-corner),paint);
                }
                paint.setStyle(Paint.Style.FILL);paint.setTextSize(dp(12));
                if(visible.stream().noneMatch(p->p.x()>=b.left() && p.x()<=b.right() && p.y()>=b.top() && p.y()<=b.bottom())){
                    String label=android.text.TextUtils.ellipsize(hit.label(),new android.text.TextPaint(paint),
                        Math.max(dp(20),getWidth()-left-dp(8)),android.text.TextUtils.TruncateAt.END).toString();
                    paint.setShadowLayer(dp(2),0,dp(1),Color.BLACK);
                    canvas.drawText(label,left,Math.max(dp(16),top-dp(5)),paint);paint.clearShadowLayer();
                }
            }
            for(var marker:visible){
                float x=marker.x()*getWidth(),y=marker.y()*getHeight();
                String label=marker.label()+(marker.remembered()?" · remembered":"")
                    +String.format(Locale.ENGLISH," · %.1f m",marker.meters());
                paint.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));paint.setTextSize(dp(13));
                label=android.text.TextUtils.ellipsize(label,new android.text.TextPaint(paint),
                    Math.max(dp(30),getWidth()-dp(24)),android.text.TextUtils.TruncateAt.END).toString();
                float length=paint.measureText(label),left=Math.max(dp(8),Math.min(x-length/2-dp(8),getWidth()-length-dp(24)));
                paint.setColor(marker.remembered()?0xaa101917:0xdd101917);
                canvas.drawRoundRect(left,y-dp(34),left+length+dp(16),y-dp(8),dp(7),dp(7),paint);
                paint.setColor(marker.remembered()?0xffb5c8bf:MINT);paint.setStrokeWidth(dp(1));
                canvas.drawLine(x,y-dp(8),x,y,paint);canvas.drawCircle(x,y,dp(3),paint);
                canvas.drawText(label,left+dp(8),y-dp(16),paint);
            }
        }
    }
}
