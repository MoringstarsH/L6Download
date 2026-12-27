package cn.l6.avm;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.*;
import android.util.Size;
import android.view.Surface;
import java.util.*;
import java.util.concurrent.atomic.AtomicLongArray;

final class CameraRig {
    private final CameraManager manager;
    private final Handler h;
    private final Surface[] surfaces;
    private final CameraDevice[] cams=new CameraDevice[4];
    private final CameraCaptureSession[] sessions=new CameraCaptureSession[4];
    private final AtomicLongArray seen;
    private final Runnable redraw;
    private final Runnable watcher=this::watch;
    final CameraHealth[] health=new CameraHealth[4];
    private volatile boolean dead;
    private int next;

    CameraRig(Context context,Handler handler,Surface[] output,boolean live,AtomicLongArray seen,Runnable redraw){
        manager=context.getSystemService(CameraManager.class);
        h=handler;surfaces=output;this.seen=seen;this.redraw=redraw;
        for(int i=0;i<4;i++)health[i]=new CameraHealth(live);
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
        h.postDelayed(()->{if(!dead){open(0);watch();}},this,0);
    }
    private void watch(){
        if(dead)return;
        long now=SystemClock.elapsedRealtime();
        for(int i=0;i<4;i++){
            CameraHealth slot=health[i];
            long time=seen.get(i);
            if(cams[i]!=null && time>0)slot.frame(time);
            if(slot.expired(now))fail(i,slot.epoch);
        }
        h.postDelayed(watcher,this,250);
    }
    void close(){close(null);}
    void close(Runnable onReleased){
        dead=true;
        h.removeCallbacksAndMessages(this);
        h.post(()->{
            for(int i=0;i<4;i++)release(i);
            if(onReleased!=null)onReleased.run();
        });
    }
    private void release(int i){
        CameraCaptureSession s=sessions[i];sessions[i]=null;
        if(s!=null){
            try{s.stopRepeating();}catch(Exception ignored){}
            try{s.close();}catch(RuntimeException ignored){}
        }
        CameraDevice c=cams[i];cams[i]=null;
        if(c!=null)try{c.close();}catch(RuntimeException ignored){}
        seen.set(i,0);
    }
    private boolean valid(int i,int token){return !dead&&health[i].epoch==token;}
    private void advance(int i){
        if(next==i && ++next<4)h.postDelayed(()->open(i+1),this,0);
    }
    void textureFailed(int i){
        if(dead)return;
        int token=health[i].epoch;
        h.postDelayed(()->fail(i,token),this,0);
    }
    private void fail(int i,int token){
        if(!valid(i,token))return;
        long delay=health[i].failed();
        release(i);redraw.run();advance(i);
        if(delay>=0)h.postDelayed(()->{if(valid(i,token+1))open(i);},this,delay);
    }
    private void open(int i){
        if(dead||manager==null||surfaces[i]==null||!surfaces[i].isValid())return;
        int token=health[i].start(SystemClock.elapsedRealtime());
        seen.set(i,0);
        try{
            manager.openCamera(""+i,new CameraDevice.StateCallback(){
                public void onDisconnected(CameraDevice c){c.close();fail(i,token);}
                public void onError(CameraDevice c,int error){c.close();fail(i,token);}
                public void onOpened(CameraDevice c){
                    if(!valid(i,token)||surfaces[i]==null||!surfaces[i].isValid()){c.close();return;}
                    cams[i]=c;
                    try{
                        c.createCaptureSession(Collections.singletonList(surfaces[i]),new CameraCaptureSession.StateCallback(){
                            public void onConfigureFailed(CameraCaptureSession s){fail(i,token);}
                            public void onConfigured(CameraCaptureSession s){
                                if(!valid(i,token)||surfaces[i]==null||!surfaces[i].isValid()){s.close();return;}
                                sessions[i]=s;
                                try{
                                    CaptureRequest.Builder b=c.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                    b.addTarget(surfaces[i]);
                                    s.setRepeatingRequest(b.build(),null,h);
                                    advance(i);
                                }catch(Exception x){fail(i,token);}
                            }
                        },h);
                    }catch(Exception x){fail(i,token);}
                }
            },h);
        }catch(Exception x){fail(i,token);}
    }
}
