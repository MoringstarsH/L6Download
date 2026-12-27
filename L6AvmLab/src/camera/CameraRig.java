package cn.l6.avm;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.*;
import android.util.Size;
import android.view.Surface;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

final class CameraRig {
    // Process-level persistent daemon callback channel & independent watchdog thread.
    // Decoupled from Activity lifetime so late HAL onOpened callbacks arriving even
    // after a 2500 ms close timeout always execute device.close() and never leak handles.
    private static final Object THREAD_LOCK=new Object();
    private static HandlerThread cameraThread,timeoutThread;
    private static Handler cameraHandler,timeoutHandler;

    static Handler cameraHandler(){
        synchronized(THREAD_LOCK){
            if(cameraHandler==null){
                cameraThread=new HandlerThread("AVM-Camera-Callback");
                cameraThread.setDaemon(true);
                cameraThread.start();
                cameraHandler=new Handler(cameraThread.getLooper());
            }
            return cameraHandler;
        }
    }
    static Handler timeoutHandler(){
        synchronized(THREAD_LOCK){
            if(timeoutHandler==null){
                timeoutThread=new HandlerThread("AVM-Camera-Watchdog");
                timeoutThread.setDaemon(true);
                timeoutThread.start();
                timeoutHandler=new Handler(timeoutThread.getLooper());
            }
            return timeoutHandler;
        }
    }

    static boolean isPreemptionException(Throwable t){
        return CameraHealth.isPreemptionCause(t,
            x->x instanceof CameraAccessException?((CameraAccessException)x).getReason():-1);
    }

    private final CameraManager manager;
    private final Handler h,watchdog;
    private final Surface[] surfaces;
    private final CameraDevice[] cams=new CameraDevice[4];
    private final CameraCaptureSession[] sessions=new CameraCaptureSession[4];
    private final Runnable redraw;
    private final Runnable watcher=this::watch;
    private final Object closeToken=new Object();
    final CameraRigCoordinator coord;
    final CameraHealth[] health;
    private volatile Runnable releaseAction;
    private volatile boolean drainTimedOut;
    private int next;

    CameraRig(Context context,Handler handler,Surface[] output,CameraRigCoordinator coord,Runnable redraw){
        manager=context.getSystemService(CameraManager.class);
        h=handler;watchdog=timeoutHandler();surfaces=output;this.coord=coord;health=coord.health;
        this.redraw=redraw;
    }
    static boolean available(Context context){
        CameraManager cm=context.getSystemService(CameraManager.class);
        if(cm==null)return false;
        int count=0;
        for(int i=0;i<4;i++)try{
            StreamConfigurationMap map=cm.getCameraCharacteristics(""+i)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes=map==null?null:map.getOutputSizes(SurfaceTexture.class);
            if(sizes!=null&&Arrays.asList(sizes).contains(new Size(1280,800)))count++;
        }catch(Exception ignored){}
        return count>=3;
    }
    void start(){
        h.postDelayed(()->{if(!coord.isStopped()&&!coord.isPreempted()){open(0);watch();}},this,0);
    }
    private void watch(){
        if(coord.isStopped()||coord.isPreempted())return;
        long now=SystemClock.elapsedRealtime();
        for(int i=0;i<4;i++){
            CameraHealth slot=health[i];
            long time=coord.seen(i);
            if(cams[i]!=null && time>0)slot.frame(time);
            if(slot.expired(now))fail(i,slot.epoch);
        }
        h.postDelayed(watcher,this,250);
    }
    // Step 1 of teardown: immediately seal open gate, cancel retries, start camera close loop
    // and independent watchdog timer BEFORE GL pause blocks the main thread.
    void beginClose(Runnable onReleased){
        releaseAction=onReleased;
        coord.gate.beginRigClose();
        coord.requestClose();
        h.removeCallbacksAndMessages(this);
        watchdog.postDelayed(this::onDrainTimeout,closeToken,CameraRigCoordinator.DRAIN_TIMEOUT_MS);
        h.post(()->{
            for(int i=0;i<4;i++)release(i);
            if(coord.markReleaseLoopDone())finishClose();
        });
    }
    // Step 2 of teardown: called on main thread once GLSurfaceView.onPause() returns.
    void onGlPaused(){
        if(coord.markGlPaused()||(drainTimedOut&&coord.canForceReleaseOnTimeout()))finishClose();
    }
    private void onDrainTimeout(){
        drainTimedOut=true;
        if(coord.canForceReleaseOnTimeout())finishClose();
    }
    private void maybeFinishClose(){
        if(coord.canFinishRelease())finishClose();
    }
    private void finishClose(){
        watchdog.removeCallbacksAndMessages(closeToken);
        if(!coord.tryMarkReleased())return;
        Runnable action=releaseAction;
        releaseAction=null;
        try{
            if(action!=null)action.run();
        }finally{
            coord.gate.finishRigClose();
        }
    }
    private void release(int i){
        CameraCaptureSession s=sessions[i];sessions[i]=null;
        if(s!=null){
            try{s.stopRepeating();}catch(Exception ignored){}
            try{s.close();}catch(RuntimeException ignored){}
        }
        CameraDevice c=cams[i];cams[i]=null;
        if(c!=null)try{c.close();}catch(RuntimeException ignored){}
        coord.clearSeen(i);
    }
    private void advance(int i){
        if(!coord.isStopped()&&!coord.isPreempted()&&next==i && ++next<4)
            h.postDelayed(()->open(i+1),this,0);
    }
    void textureFailed(int i,int originalToken){
        if(originalToken<=0||coord.isStopped()||coord.isPreempted())return;
        h.postDelayed(()->fail(i,originalToken),this,0);
    }
    private void preemptAll(){
        if(!coord.preemptAll())return;
        h.removeCallbacksAndMessages(this);
        for(int i=0;i<4;i++)release(i);
        redraw.run();
    }
    private void handleCameraException(int i,int token,Throwable x){
        if(coord.isStopped())return;
        if(isPreemptionException(x))preemptAll();
        else fail(i,token);
    }
    private void fail(int i,int token){
        long delay=coord.failChannel(i,token);
        if(delay==-2)return;
        release(i);redraw.run();advance(i);
        if(delay>=0)h.postDelayed(()->{
            if(coord.isSessionValid(i,token+1))open(i);
        },this,delay);
    }
    private void open(int i){
        if(coord.isStopped()||coord.isPreempted()||manager==null||surfaces[i]==null||!surfaces[i].isValid())return;
        int token=coord.beginOpen(i,SystemClock.elapsedRealtime());
        if(token<0)return;
        final AtomicBoolean settled=new AtomicBoolean(false);
        try{
            manager.openCamera(""+i,new CameraDevice.StateCallback(){
                public void onDisconnected(CameraDevice c){
                    try{c.close();}catch(RuntimeException ignored){}
                    if(settled.compareAndSet(false,true)){
                        coord.onOpenTerminated(i,token);
                        maybeFinishClose();
                    }
                    if(!coord.isStopped())preemptAll();
                }
                public void onError(CameraDevice c,int error){
                    try{c.close();}catch(RuntimeException ignored){}
                    boolean deferred=false;
                    if(settled.compareAndSet(false,true)){
                        deferred=coord.onOpenTerminated(i,token);
                        maybeFinishClose();
                    }
                    if(coord.isStopped())return;
                    if(CameraHealth.isPreemptionError(error))preemptAll();
                    else if(deferred)h.postDelayed(()->open(i),CameraRig.this,0);
                    else fail(i,token);
                }
                public void onOpened(CameraDevice c){
                    boolean valid=settled.compareAndSet(false,true)&&coord.onOpenArrived(i,token);
                    if(!valid||surfaces[i]==null||!surfaces[i].isValid()){
                        try{c.close();}catch(RuntimeException ignored){}
                        maybeFinishClose();
                        if(!coord.isStopped()&&!coord.isPreempted()&&coord.consumeDeferredRetry(i))
                            h.postDelayed(()->open(i),CameraRig.this,0);
                        return;
                    }
                    cams[i]=c;
                    try{
                        c.createCaptureSession(Collections.singletonList(surfaces[i]),new CameraCaptureSession.StateCallback(){
                            public void onConfigureFailed(CameraCaptureSession s){fail(i,token);}
                            public void onConfigured(CameraCaptureSession s){
                                if(!coord.isSessionValid(i,token)||surfaces[i]==null||!surfaces[i].isValid()){
                                    try{s.close();}catch(RuntimeException ignored){}
                                    return;
                                }
                                sessions[i]=s;
                                try{
                                    CaptureRequest.Builder b=c.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                    b.addTarget(surfaces[i]);
                                    final int activeEpoch=coord.activateSession(i,token);
                                    if(activeEpoch<=0){release(i);return;}
                                    s.setRepeatingRequest(b.build(),new CameraCaptureSession.CaptureCallback(){
                                        public void onCaptureStarted(CameraCaptureSession session,CaptureRequest req,long timestamp,long frameNumber){
                                            coord.recordCaptureStarted(i,token,activeEpoch,timestamp);
                                        }
                                    },h);
                                    advance(i);
                                }catch(Exception x){handleCameraException(i,token,x);}
                            }
                        },h);
                    }catch(Exception x){handleCameraException(i,token,x);}
                }
            },h);
        }catch(Exception x){
            if(settled.compareAndSet(false,true)){
                coord.onOpenTerminated(i,token);
                maybeFinishClose();
            }
            handleCameraException(i,token,x);
        }
    }
}
