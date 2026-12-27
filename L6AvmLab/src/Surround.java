package cn.l6.avm;

import android.app.Activity;
import android.os.*;
import android.view.*;
import android.widget.FrameLayout;

public class Surround extends Activity {
    final Handler h=new Handler(Looper.getMainLooper());
    final Handler cameras=CameraRig.cameraHandler();
    final PreemptionGate preemptionGate=PreemptionGate.global();
    int request;
    State state;
    boolean foreground,waiting,asked;
    FrameLayout stage;
    Controls ui;
    Engine current;
    MockVehicleSignalProvider mock;
    final VehicleSignalProvider hardware=new HardwareVehicleSignalProviderStub();
    final VehicleLinkageController link=new VehicleLinkageController();
    final Runnable poll=()->signal(false);
    final Runnable hardwareUpdate=()->h.post(()->{if(foreground&&mock==null)signal(false);});
    final Runnable preemptionNotify=()->h.post(this::syncPreemptionUi);

    boolean isPreempted(){return preemptionGate.isPreempted();}

    void signal(){signal(true);}
    void signal(boolean changed){
        h.removeCallbacks(poll);
        long now=SystemClock.elapsedRealtime();
        VehicleSignalProvider source=mock==null?hardware:mock;
        VehicleState prev=state.vehicle;
        VehicleState next=HardwareVehicleSignalProviderStub.fresh(source.read(now),now);
        boolean telemetryChanged=!next.sameTelemetry(prev);
        state.vehicle=next;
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
            }else if(!isPreempted())connect();
        }
        if(ui.title!=null&&(changed||telemetryChanged||was!=link.standby))ui.refresh();
        if(foreground&&mock!=null)h.postDelayed(poll,200);
    }
    void manual(){
        boolean wake=link.standby;
        link.manual();
        if(wake&&!isPreempted()){ui.refresh();connect();}
    }
    void syncPreemptionUi(){
        if(!isPreempted())return;
        request++;
        stop();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        status("相机已让出","相机被系统或原厂占用，已自动让出");
        if(ui!=null&&ui.title!=null)ui.refresh();
    }
    void recoverFromPreemption(){
        preemptionGate.clearForManualRecovery();
        asked=false;
        if(link.standby)link.manual();
        if(ui!=null&&ui.title!=null)ui.refresh();
        connect();
    }
    void reconnect(){
        recoverFromPreemption();
    }

    public void onCreate(Bundle b){
        super.onCreate(b);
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
        preemptionGate.setListener(preemptionNotify);
        hardware.subscribe(hardwareUpdate);
        WindowInsetsController c=getWindow().getInsetsController();
        if(c!=null){
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            c.hide(WindowInsets.Type.systemBars());
        }
        signal();
        if(isPreempted()){
            syncPreemptionUi();
            return;
        }
        if(!link.standby&&current==null)connect();
    }
    void connect(){
        if(!foreground||waiting||link.standby||isPreempted())return;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        int token=++request;
        int gateGen=preemptionGate.generation();
        cameras.post(()->{
            boolean available=CameraRig.available(this);
            h.post(()->{
                if(token==request&&foreground&&!link.standby&&!waiting
                    &&!isPreempted()&&preemptionGate.generation()==gateGen){
                    ready(available,token,gateGen);
                }
            });
        });
    }
    void ready(boolean available,int token,int gateGen){
        if(token!=request||!foreground||link.standby||isPreempted()||preemptionGate.generation()!=gateGen)return;
        boolean granted=checkSelfPermission(android.Manifest.permission.CAMERA)==0;
        if(available&&!granted&&!asked){
            waiting=asked=true;
            requestPermissions(new String[]{android.Manifest.permission.CAMERA},9);
            return;
        }
        boolean live=available&&granted;
        if(live&&current!=null)stop();
        if(live&&preemptionGate.isHandoffBusy()){
            // Serialize cross-group live handoff so previous rig finishes closing cameras first.
            preemptionGate.runWhenClosed(()->h.post(()->{
                if(token==request&&foreground&&!link.standby&&!waiting
                    &&!isPreempted()&&preemptionGate.generation()==gateGen){
                    start(true);
                }
            }));
            return;
        }
        start(live);
    }
    public void onRequestPermissionsResult(int code,String[] names,int[] grants){
        super.onRequestPermissionsResult(code,names,grants);
        if(code==9){waiting=false;connect();}
    }
    void start(boolean live){
        if(live&&isPreempted())return;
        stop();
        current=new Engine(this,live);
        stage.addView(current.view,0);
        current.tick();
    }
    void failure(String reason){
        if(current==null)return;
        boolean fallback=current.live;
        stop();
        if(fallback&&!isPreempted())start(false);
        else if(!isPreempted())status("画面不可用",reason);
    }
    void status(String mode,String fps){ui.status(mode,fps);}
    void stop(){
        Engine e=current;
        current=null;
        if(e!=null){
            e.dead=true;
            h.removeCallbacks(e.ticker);
            // Seal open gate & cancel retries immediately before GL pause blocks main thread.
            e.rig.beginClose(e::release);
            e.view.onPause();
            stage.removeView(e.view);
            e.rig.onGlPaused();
        }
    }
    protected void onPause(){
        foreground=false;request++;h.removeCallbacks(poll);
        hardware.unsubscribe();
        stop();
        super.onPause();
    }
    protected void onDestroy(){
        h.removeCallbacksAndMessages(null);
        preemptionGate.setListener(null);
        hardware.unsubscribe();
        stop();
        super.onDestroy();
    }
    public void onBackPressed(){
        if(!ui.dismissPanel())super.onBackPressed();
    }
}
