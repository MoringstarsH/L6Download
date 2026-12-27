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
    private final CameraManager manager;
    private final Handler h;
    private final Surface[] surfaces;
    private final CameraDevice[] cams=new CameraDevice[4];
    private final CameraCaptureSession[] sessions=new CameraCaptureSession[4];
    private final Runnable redraw,onPreempted;
    private final Runnable watcher=this::watch;
    private final Object closeToken=new Object();
    final CameraRigCoordinator coord;
    final CameraHealth[] health;
    private volatile Runnable releaseAction;
    private int next;

    CameraRig(Context context,Handler handler,Surface[] output,CameraRigCoordinator coord,
              Runnable redraw,Runnable onPreempted){
        manager=context.getSystemService(CameraManager.class);
        h=handler;surfaces=output;this.coord=coord;health=coord.health;
        this.redraw=redraw;this.onPreempted=onPreempted;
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
    void close(){close(null);}
    void close(Runnable onReleased){
        releaseAction=onReleased;
        coord.requestClose();
        h.removeCallbacksAndMessages(this);
        h.post(()->{
            for(int i=0;i<4;i++)release(i);
            if(coord.canFinishRelease())finishClose();
            else h.postDelayed(this::finishClose,closeToken,CameraRigCoordinator.DRAIN_TIMEOUT_MS);
        });
    }
    private void maybeFinishClose(){
        if(coord.canFinishRelease())finishClose();
    }
    private void finishClose(){
        h.removeCallbacksAndMessages(closeToken);
        if(!coord.tryMarkReleased())return;
        Runnable action=releaseAction;
        releaseAction=null;
        if(action!=null)action.run();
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
    void textureFailed(int i){
        if(coord.isStopped()||coord.isPreempted())return;
        int token=health[i].epoch;
        h.postDelayed(()->fail(i,token),this,0);
    }
    private void preemptAll(){
        if(!coord.preemptAll())return;
        h.removeCallbacksAndMessages(this);
        for(int i=0;i<4;i++)release(i);
        redraw.run();
        if(onPreempted!=null)onPreempted.run();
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
                    if(settled.compareAndSet(false,true)){coord.onOpenTerminated(i);maybeFinishClose();}
                    if(!coord.isStopped())preemptAll();
                }
                public void onError(CameraDevice c,int error){
                    try{c.close();}catch(RuntimeException ignored){}
                    if(settled.compareAndSet(false,true)){coord.onOpenTerminated(i);maybeFinishClose();}
                    if(coord.isStopped())return;
                    if(CameraHealth.isPreemptionError(error))preemptAll();
                    else fail(i,token);
                }
                public void onOpened(CameraDevice c){
                    boolean valid=settled.compareAndSet(false,true)&&coord.onOpenArrived(i,token);
                    if(!valid||surfaces[i]==null||!surfaces[i].isValid()){
                        try{c.close();}catch(RuntimeException ignored){}
                        maybeFinishClose();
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
                                    s.setRepeatingRequest(b.build(),null,h);
                                    if(coord.activateSession(i,token)<=0){release(i);return;}
                                    advance(i);
                                }catch(Exception x){fail(i,token);}
                            }
                        },h);
                    }catch(Exception x){fail(i,token);}
                }
            },h);
        }catch(CameraAccessException x){
            if(settled.compareAndSet(false,true)){coord.onOpenTerminated(i);maybeFinishClose();}
            if(!coord.isStopped()){
                int r=x.getReason();
                if(r==CameraAccessException.CAMERA_IN_USE||r==CameraAccessException.MAX_CAMERAS_IN_USE)preemptAll();
                else fail(i,token);
            }
        }catch(Exception x){
            if(settled.compareAndSet(false,true)){coord.onOpenTerminated(i);maybeFinishClose();}
            if(!coord.isStopped())fail(i,token);
        }
    }
}
