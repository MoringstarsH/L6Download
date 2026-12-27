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
    }
    static void pinch(){
        int prior=151;
        for(int d=10;d<=200;d++){
            int f=Preferences.pinch(130,100,d);
            check(f>=80&&f<=150&&f<=prior);prior=f;
        }
        check(Preferences.pinch(130,100,Float.NaN)==130);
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
    }
    public static void main(String[] args){
        preferences();cameras();pinch();trajectory();linkage();
        System.out.println("PASS "+checks+" system checks");
    }
}
