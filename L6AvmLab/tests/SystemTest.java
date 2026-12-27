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
    public static void main(String[] args){
        preferences();cameras();pinch();
        System.out.println("PASS "+checks+" system checks");
    }
}
