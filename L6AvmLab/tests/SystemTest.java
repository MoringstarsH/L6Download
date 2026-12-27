package cn.l6.avm;

import java.util.*;

final class SystemTest {
    static int checks;
    static void check(boolean ok){
        checks++;
        if(!ok)throw new AssertionError("check "+checks);
    }
    static void preferences(){
        Map<String,Object> m=new HashMap<>();
        m.put("start",9);m.put("last",0);m.put("preset",117);m.put("2/1",-3);
        m.put("flip","broken");m.put("threshold",33);m.put("3/0",143);
        Map<String,Object> x=Preferences.clean(m);
        check(x.get("start").equals(-1));check(x.get("last").equals(0));
        check(x.get("flip").equals(true));check(x.get("threshold").equals(15));
        check(x.get("2/1").equals(100));check(x.get("3/0").equals(143));
        check(x.get("preset").equals(0));check(Preferences.clean(x).equals(x));
        x.put("schema",999);check(Preferences.clean(x).get("3/0").equals(130));
        // Corrupted / null / wrong-type preferences and legacy migration
        Map<String,Object> fromNull=Preferences.clean(null);
        check(fromNull.get("schema").equals(Preferences.VERSION));
        check(fromNull.get("mode").equals(2));
        check(fromNull.get("park").equals(false));
        Map<String,Object> legacyOff=new HashMap<>();legacyOff.put("guides",false);
        check(Preferences.clean(legacyOff).get("mode").equals(0));
        Map<String,Object> legacyOn=new HashMap<>();legacyOn.put("guides",true);
        check(Preferences.clean(legacyOn).get("mode").equals(1));
        Map<String,Object> corrupt=new HashMap<>();
        corrupt.put("schema","bad");corrupt.put("last",null);corrupt.put("speed",123L);
        corrupt.put("0/0",Double.NaN);corrupt.put("1/2",999);corrupt.put("2/6",-999);
        corrupt.put("unknown",Collections.singleton("junk"));
        Map<String,Object> cleaned=Preferences.clean(corrupt);
        check(!cleaned.containsKey("unknown"));
        check(cleaned.get("schema").equals(Preferences.VERSION));
        check(cleaned.get("last").equals(3));
        check(cleaned.get("speed").equals(true));
        check(cleaned.get("0/0").equals(130));
        check(cleaned.get("1/2").equals(0));
        check(cleaned.get("2/6").equals(0));
        // All 4 cameras x 7 axes extremes stay within declared bounds
        Map<String,Object> bounds=new HashMap<>();
        for(int i=0;i<4;i++)for(int a=0;a<7;a++){
            bounds.put(i+"/"+a,CameraTuningProfile.min(a)+((i+a)%2==0?-1:CameraTuningProfile.range(a)+1));
        }
        Map<String,Object> bounded=Preferences.clean(bounds);
        CameraTuningProfile def=CameraTuningProfile.defaults();
        for(int i=0;i<4;i++)for(int a=0;a<7;a++)check(bounded.get(i+"/"+a).equals(def.get(a)));
    }
    static void cameras(){
        CameraHealth[] c=new CameraHealth[4];
        for(int i=0;i<4;i++){c[i]=new CameraHealth(true);c[i].start(1);c[i].frame(30);}
        for(int i:new int[]{0,1,3})c[i].frame(1820);
        check(c[2].expired(1831));
        check(c[2].failed()==500);
        for(int i:new int[]{0,1,3})check(!c[i].expired(1831)&&c[i].status==CameraHealth.Status.STREAMING);
        int token=c[2].start(2331);
        check(c[2].status==CameraHealth.Status.RECOVERING);
        c[2].frame(2350);check(c[2].status==CameraHealth.Status.STREAMING);
        for(int n=1;n<=4;n++){check(c[2].failed()==(500L<<n));c[2].start(2500+n);}
        check(c[2].failed()==-1);check(c[2].epoch!=token);
        check(new CameraHealth(false).status==CameraHealth.Status.SAMPLE_MODE);
        // Stability >= 5000ms resets exponential backoff retry budget
        CameraHealth recover=new CameraHealth(true);
        recover.start(100);
        check(recover.failed()==500);
        recover.start(700);
        check(recover.failed()==1000);
        // Late frame while STALE must be ignored
        recover.frame(800);check(recover.status==CameraHealth.Status.STALE);
        recover.start(2000);
        recover.frame(2050);check(recover.status==CameraHealth.Status.STREAMING);
        recover.frame(7049);check(recover.retries==2);
        recover.frame(7050);check(recover.retries==0);
        check(recover.failed()==500);check(!recover.exhausted);
    }
    static void pinch(){
        int prior=151;
        for(int d=10;d<=200;d++){
            int f=Preferences.pinch(130,100,d);
            check(f>=80&&f<=150&&f<=prior);prior=f;
        }
        check(Preferences.pinch(130,100,Float.NaN)==130);
        check(Preferences.pinch(130,Float.POSITIVE_INFINITY,100)==130);
        check(Preferences.pinch(130,100,Float.NEGATIVE_INFINITY)==130);
        check(Preferences.pinch(130,0,50)==130);
        check(Preferences.pinch(130,1,50)==130);
        check(Preferences.pinch(130,100,0)==130);
        check(Preferences.pinch(130,100,-10)==130);
        check(Preferences.pinch(130,100,1)==150);
        check(Preferences.pinch(130,100,10000)==80);
        check(Preferences.pinch(130,100,130)==100);
    }
    static void trajectory(){
        AckermannTrajectory path=new AckermannTrajectory();
        for(double angle:new double[]{0,.1,-.1,.5,.50001,180,-180,540,-540}){
            for(boolean reverse:new boolean[]{true,false})for(double d:new double[]{0,.5,1,2,4.5}){
                double[] l=path.wheel(angle,reverse,false,d),r=path.wheel(-angle,reverse,true,d);
                check(Double.isFinite(l[0]+l[1]));
                check(Math.abs(l[0]+r[0])<1e-9&&Math.abs(l[1]-r[1])<1e-9);
                if(Math.abs(angle)<.51)check(Math.abs(l[0]+.812)<1e-5&&Math.abs(l[1]-d)<1e-5);
                double[] center=path.center(angle,reverse);
                if(center!=null){
                    double initial=Math.hypot(-.812-center[0],center[1]);
                    check(Math.abs(Math.hypot(l[0]-center[0],l[1]-center[1])-initial)<1e-6);
                }
            }
        }
    }
    static void linkage(){
        MockVehicleSignalProvider p=new MockVehicleSignalProvider();
        VehicleLinkageController link=new VehicleLinkageController();
        link.update(p.read(0),0,true,true,15,false);check(!link.standby);
        p.gear=VehicleState.Gear.R;
        link.update(p.read(5),5,true,true,15,false);check(link.view==3);
        link.manual();link.update(p.read(6),6,true,true,15,false);check(link.view==-1);
        p.gear=VehicleState.Gear.D;
        link.update(p.read(8),8,true,true,15,false);check(link.view==2);
        p.speed=16;
        link.update(p.read(10),10,true,true,15,false);
        link.update(p.read(1509),1509,true,true,15,false);check(!link.standby);
        link.update(p.read(1510),1510,true,true,15,false);check(link.standby);
        link.manual();link.update(p.read(1600),1600,true,true,15,false);check(!link.standby);
        p.speed=15;link.update(p.read(1700),1700,true,true,15,false);
        p.speed=17;link.update(p.read(1800),1800,true,true,15,false);
        link.update(p.read(3500),3500,true,true,15,false);check(link.standby);
        p.speed=12;link.update(p.read(3600),3600,true,true,15,false);check(!link.standby);
        p.gear=VehicleState.Gear.P;
        link.update(p.read(4000),4000,true,true,15,true);
        link.update(p.read(6999),6999,true,true,15,true);check(!link.standby);
        link.update(p.read(7000),7000,true,true,15,true);check(link.standby);
        link.update(p.read(7000),8200,true,true,15,true);check(!link.standby);
        p.gear=VehicleState.Gear.R;p.speed=30;
        link.update(p.read(8300),8300,false,false,15,true);
        link.update(p.read(12500),12500,false,false,15,true);check(link.view==-1&&!link.standby);
        VehicleState s=p.read(1);int[] radar=s.radarCm();radar[0]=29;check(s.radar(0)==180);
        check(Radar.nearest(VehicleState.unavailable())==-1);
        int[] levels={-1,-1,3,3,2,2,1,1,0,0,-1};
        int index=0;
        for(int cm:new int[]{-1,0,1,40,41,70,71,120,121,500,501})check(Radar.level(cm)==levels[index++]);
        // Hardware freshness, defensive VehicleState bounds, and rapid transitions
        VehicleState hw=new VehicleState(VehicleState.Gear.R,5.5,720,new int[]{0,35,501,-2},VehicleState.Source.HARDWARE,1000);
        check(hw.source==VehicleState.Source.HARDWARE&&hw.steeringAngleDeg==540);
        check(hw.radar(0)==-1&&hw.radar(1)==35&&hw.radar(2)==-1&&hw.radar(3)==-1&&hw.radar(7)==-1);
        check(HardwareVehicleSignalProviderStub.fresh(hw,2000).source==VehicleState.Source.HARDWARE);
        check(HardwareVehicleSignalProviderStub.fresh(hw,2001).source==VehicleState.Source.UNAVAILABLE);
        check(HardwareVehicleSignalProviderStub.fresh(hw,999).source==VehicleState.Source.UNAVAILABLE);
        check(HardwareVehicleSignalProviderStub.fresh(null,1000).source==VehicleState.Source.UNAVAILABLE);
        check(new HardwareVehicleSignalProviderStub().read(1000).source==VehicleState.Source.UNAVAILABLE);
        check(new VehicleState(VehicleState.Gear.D,-1,0,null,VehicleState.Source.HARDWARE,100).source==VehicleState.Source.UNAVAILABLE);
        check(new VehicleState(VehicleState.Gear.D,301,0,null,VehicleState.Source.HARDWARE,100).source==VehicleState.Source.UNAVAILABLE);
        check(new VehicleState(VehicleState.Gear.D,Double.NaN,0,null,VehicleState.Source.HARDWARE,100).source==VehicleState.Source.UNAVAILABLE);
        check(new VehicleState(VehicleState.Gear.D,10,Double.POSITIVE_INFINITY,null,VehicleState.Source.HARDWARE,100).source==VehicleState.Source.UNAVAILABLE);
    }
    static void inFlightOpenDrain(){
        CameraRigCoordinator coord=new CameraRigCoordinator(true);
        int t0=coord.beginOpen(0,100);
        int t1=coord.beginOpen(1,110);
        check(t0>0&&t1>0&&coord.inFlightCount()==2&&coord.opening[0]&&coord.opening[1]);
        // stop/close while openCamera() is still in-flight must NOT release immediately
        check(!coord.requestClose());
        check(coord.isStopped()&&!coord.canFinishRelease());
        check(coord.beginOpen(2,120)==-1);
        check(!coord.awaitInFlightDrained(25));
        // Late onOpened on channel 0 must be rejected so caller immediately closes CameraDevice
        check(!coord.onOpenArrived(0,t0));
        check(coord.inFlightCount()==1&&!coord.opening[0]&&!coord.canFinishRelease());
        // Late onOpened arriving asynchronously on channel 1 completes the drain
        Thread late=new Thread(()->{
            try{Thread.sleep(20);}catch(InterruptedException ignored){}
            check(!coord.onOpenArrived(1,t1));
        });
        late.start();
        check(coord.awaitInFlightDrained(500));
        try{late.join(500);}catch(InterruptedException ignored){}
        check(coord.inFlightCount()==0&&!coord.opening[1]&&coord.canFinishRelease());
        check(coord.tryMarkReleased());
        check(!coord.tryMarkReleased());
        check(!coord.canFinishRelease());
    }
    static void preemptionYield(){
        check(CameraHealth.isPreemptionError(CameraHealth.ERROR_CAMERA_IN_USE));
        check(CameraHealth.isPreemptionError(CameraHealth.ERROR_MAX_CAMERAS_IN_USE));
        check(!CameraHealth.isPreemptionError(3)&&!CameraHealth.isPreemptionError(4)&&!CameraHealth.isPreemptionError(5));
        CameraRigCoordinator coord=new CameraRigCoordinator(true);
        int t0=coord.beginOpen(0,100);check(coord.onOpenArrived(0,t0));
        int e0=coord.activateSession(0,t0);check(e0>0);
        check(coord.onFrameAvailable(0)&&coord.acceptRenderedFrame(0,coord.consumePendingFrame(0),120));
        coord.health[0].frame(120);check(coord.isRenderable(0));
        int t1=coord.beginOpen(1,130);check(coord.onOpenArrived(1,t1));
        int t2=coord.beginOpen(2,140); // still in-flight
        check(coord.inFlightCount()==1);
        // Any channel disconnected / IN_USE / MAX_CAMERAS_IN_USE preempts the whole group
        check(coord.preemptAll());
        check(!coord.preemptAll());
        check(coord.isPreempted());
        for(int i=0;i<4;i++){
            check(coord.health[i].status==CameraHealth.Status.PREEMPTED);
            check(!coord.health[i].exhausted&&!coord.isRenderable(i)&&coord.seen(i)==0);
        }
        // Further opens, retries, and stale frames are all blocked; late open is immediately rejected
        check(coord.beginOpen(3,150)==-1);
        check(coord.failChannel(0,t0)==-2);
        check(!coord.onOpenArrived(2,t2)&&coord.inFlightCount()==0);
        coord.health[0].frame(200);
        check(coord.health[0].status==CameraHealth.Status.PREEMPTED);
        // Only manual recovery (new coordinator instance) restarts opening
        CameraRigCoordinator manualRecovery=new CameraRigCoordinator(true);
        int freshTok=manualRecovery.beginOpen(0,300);
        check(freshTok>0&&manualRecovery.onOpenArrived(0,freshTok));
    }
    static void frameEpochIsolation(){
        CameraRigCoordinator coord=new CameraRigCoordinator(true);
        int t1=coord.beginOpen(0,100);check(coord.onOpenArrived(0,t1));
        // Frame before session activation is drained as -1 and never marks seen/renderable
        check(coord.onFrameAvailable(0));
        int pre=coord.consumePendingFrame(0);
        check(pre==-1&&!coord.acceptRenderedFrame(0,pre,110)&&coord.seen(0)==0&&!coord.isRenderable(0));
        // Activate session 1 -> frames with epoch e1 are accepted
        int e1=coord.activateSession(0,t1);check(e1>0);
        check(coord.onFrameAvailable(0));
        int f1=coord.consumePendingFrame(0);
        check(f1==e1&&coord.acceptRenderedFrame(0,f1,150)&&coord.seen(0)==150&&coord.isRenderable(0));
        // Channel fails -> epoch invalidated, seen cleared, late e1 frame rejected
        check(coord.failChannel(0,t1)==500);
        check(coord.seen(0)==0&&!coord.isRenderable(0));
        check(!coord.acceptRenderedFrame(0,e1,160)&&coord.seen(0)==0);
        // Reconnect session 2 -> monotonic epoch e2 > e1; stale e1 frame still rejected after activation
        int t2=coord.beginOpen(0,700);check(coord.onOpenArrived(0,t2));
        int e2=coord.activateSession(0,t2);check(e2>e1);
        check(!coord.acceptRenderedFrame(0,e1,710)&&coord.seen(0)==0&&!coord.isRenderable(0));
        // Only a frame arriving after session 2 activation sets seen and renders
        check(coord.onFrameAvailable(0));
        int f2=coord.consumePendingFrame(0);
        check(f2==e2&&coord.acceptRenderedFrame(0,f2,720)&&coord.seen(0)==720&&coord.isRenderable(0));
        // Sample mode starts active on epoch 1
        CameraRigCoordinator sample=new CameraRigCoordinator(false);
        check(sample.onFrameAvailable(3));
        int sf=sample.consumePendingFrame(3);
        check(sf==1&&sample.acceptRenderedFrame(3,sf,10)&&sample.isRenderable(3));
    }
    static void gestureLockAndCancel(){
        final int[] swipes={0,-1};
        final int[] tuneCalls={0,-1};
        final CameraTuningProfile[] saved=new CameraTuningProfile[4];
        for(int i=0;i<4;i++)saved[i]=CameraTuningProfile.defaults();
        saved[2]=saved[2].with(CameraTuningProfile.YAW,20).with(CameraTuningProfile.PITCH,-10);
        saved[3]=saved[3].with(CameraTuningProfile.YAW,-16).with(CameraTuningProfile.PITCH,14);
        GestureSession.Sink sink=new GestureSession.Sink(){
            public void onSwipeSelect(int directionId){swipes[0]++;swipes[1]=directionId;}
            public void onTuneCamera(int lockedCameraIndex,CameraTuningProfile profile){
                tuneCalls[0]++;tuneCalls[1]=lockedCameraIndex;saved[lockedCameraIndex]=profile;
            }
        };
        // Case 1: tuning drawer dismissed mid-drag -> MOVE/UP must NOT trigger swipe or write
        GestureSession g=new GestureSession();
        check(g.onEvent(GestureSession.DOWN,1,720,400,0,1440,1920,110,true,2,saved[2],sink));
        check(g.onEvent(GestureSession.MOVE,1,900,300,0,1440,1920,110,true,2,saved[2],sink));
        check(tuneCalls[0]==1&&tuneCalls[1]==2);
        // Mid-drag drawer closes (tuning becomes false)
        check(g.onEvent(GestureSession.MOVE,1,1200,400,0,1440,1920,110,false,2,saved[2],sink));
        check(g.onEvent(GestureSession.UP,1,1300,400,0,1440,1920,110,false,2,saved[2],sink));
        check(swipes[0]==0&&tuneCalls[0]==1&&g.cancelled);
        // Next fresh ACTION_DOWN in swipe mode works normally
        check(g.onEvent(GestureSession.DOWN,1,300,400,0,1440,1920,110,false,2,saved[2],sink));
        check(g.onEvent(GestureSession.UP,1,900,400,0,1440,1920,110,false,2,saved[2],sink));
        check(swipes[0]==1&&swipes[1]==0);
        // Case 2: active camera changes mid-drag in tuning mode -> must NOT write old camera baseline to new camera
        CameraTuningProfile rearBefore=saved[3];
        int tunesBefore=tuneCalls[0];
        check(g.onEvent(GestureSession.DOWN,1,720,400,0,1440,1920,110,true,2,saved[2],sink));
        check(g.onEvent(GestureSession.MOVE,1,920,320,0,1440,1920,110,true,3,saved[3],sink));
        check(g.onEvent(GestureSession.UP,1,950,300,0,1440,1920,110,true,3,saved[3],sink));
        check(tuneCalls[0]==tunesBefore&&saved[3]==rearBefore&&g.cancelled);
        // Case 3: explicit cancelActiveGesture() during swipe prevents swipe on UP
        check(g.onEvent(GestureSession.DOWN,1,900,400,0,1440,1920,110,false,3,saved[3],sink));
        g.cancel();
        check(g.onEvent(GestureSession.UP,1,200,400,0,1440,1920,110,false,3,saved[3],sink));
        check(swipes[0]==1);
    }
    public static void main(String[] args){
        preferences();cameras();pinch();trajectory();linkage();
        inFlightOpenDrain();preemptionYield();frameEpochIsolation();gestureLockAndCancel();
        System.out.println("PASS "+checks+" system checks");
    }
}
