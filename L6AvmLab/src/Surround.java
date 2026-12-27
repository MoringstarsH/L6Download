package cn.l6.avm;

import android.app.Activity;
import android.os.*;
import android.view.*;
import android.widget.FrameLayout;

public class Surround extends Activity {
    final Handler h=new Handler(Looper.getMainLooper());
    final HandlerThread cameraThread=new HandlerThread("AVM-Camera");
    final Object lifecycleLock=new Object();
    Handler cameras;
    int request,pendingCloses;
    boolean destroying,preempted;
    FrameLayout stage;
    Controls ui;
    Engine current;
    MockVehicleSignalProvider mock;
    final VehicleSignalProvider hardware=new HardwareVehicleSignalProviderStub();
    final VehicleLinkageController link=new VehicleLinkageController();
    final Runnable poll=()->signal(false);
    void signal(){signal(true);}
    void signal(boolean changed){
        h.removeCallbacks(poll);
        long now=SystemClock.elapsedRealtime();
        VehicleSignalProvider source=mock==null?hardware:mock;
        state.vehicle=HardwareVehicleSignalProviderStub.fresh(source.read(now),now);
        boolean was=link.standby;
        link.update(state.vehicle,now,state.prefs.getBoolean("gear",true),
            state.prefs.getBoolean("speed",true),state.prefs.getInt("threshold",15),
            state.prefs.getBoolean("park",false));
        if(link.view>=0)ui.direction(link.view);
        if(was!=link.standby){
            if(link.standby){
                request++;stop();
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                status("已待机","摄像头已释放");
            }else if(!preempted)connect();
        }
        if(ui.title!=null&&(changed||was!=link.standby))ui.refresh();
        if(foreground&&mock!=null)h.postDelayed(poll,200);
    }
    void manual(){
        boolean wake=link.standby;
        link.manual();
        if(wake&&!preempted){ui.refresh();connect();}
    }
    void onCameraPreempted(){
        preempted=true;
        request++;
        stop();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        status("相机已让出","相机被系统或原厂占用，已自动让出");
        if(ui.title!=null)ui.refresh();
    }
    void recoverFromPreemption(){
        preempted=false;
        asked=false;
        if(link.standby)link.manual();
        if(ui.title!=null)ui.refresh();
        connect();
    }
    void reconnect(){
        recoverFromPreemption();
    }
    State state;
    boolean foreground,waiting,asked;

    public void onCreate(Bundle b){
        super.onCreate(b);
        cameraThread.start();cameras=new Handler(cameraThread.getLooper());
        state=new State(getSharedPreferences("avm",MODE_PRIVATE));
        stage=new FrameLayout(this);
        stage.setBackgroundColor(0xff07090c);
        setContentView(stage);
        ui=new Controls(this);
        stage.addView(ui);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    protected void onResume(){
        super.onResume();
        foreground=true;
        WindowInsetsController c=getWindow().getInsetsController();
        if(c!=null){
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            c.hide(WindowInsets.Type.systemBars());
        }
        signal();
        if(!link.standby&&!preempted&&current==null)connect();
    }
    void connect(){
        if(!foreground||waiting||link.standby||preempted)return;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        int token=++request;
        cameras.post(()->{
            boolean available=CameraRig.available(this);
            h.post(()->{if(token==request&&foreground&&!link.standby&&!waiting&&!preempted)ready(available);});
        });
    }
    void ready(boolean available){
        boolean granted=checkSelfPermission(android.Manifest.permission.CAMERA)==0;
        if(available&&!granted&&!asked){
            waiting=asked=true;
            requestPermissions(new String[]{android.Manifest.permission.CAMERA},9);
            return;
        }
        start(available&&granted);
    }
    public void onRequestPermissionsResult(int code,String[] names,int[] grants){
        super.onRequestPermissionsResult(code,names,grants);
        if(code==9){waiting=false;connect();}
    }
    void start(boolean live){
        stop();
        current=new Engine(this,live);
        stage.addView(current.view,0);
        current.tick();
    }
    void failure(String reason){
        if(current==null)return;
        boolean fallback=current.live;
        stop();
        if(fallback)start(false);
        else status("画面不可用",reason);
    }
    void status(String mode,String fps){ui.status(mode,fps);}
    void stop(){
        Engine e=current;
        current=null;
        if(e!=null){
            e.dead=true;
            h.removeCallbacks(e.ticker);
            e.view.onPause();
            stage.removeView(e.view);
            synchronized(lifecycleLock){pendingCloses++;}
            e.rig.close(()->{
                e.release();
                onRigClosed();
            });
        }
    }
    private void onRigClosed(){
        boolean quit;
        synchronized(lifecycleLock){
            if(pendingCloses>0)pendingCloses--;
            quit=destroying&&pendingCloses==0;
        }
        if(quit)cameraThread.quitSafely();
    }
    protected void onPause(){
        foreground=false;request++;h.removeCallbacks(poll);
        stop();
        super.onPause();
    }
    protected void onDestroy(){
        h.removeCallbacksAndMessages(null);
        stop();
        boolean quitNow;
        synchronized(lifecycleLock){
            destroying=true;
            quitNow=pendingCloses==0;
        }
        if(quitNow)cameraThread.quitSafely();
        super.onDestroy();
    }
    public void onBackPressed(){
        if(!ui.dismissPanel())super.onBackPressed();
    }
}
