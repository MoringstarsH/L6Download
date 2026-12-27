package cn.l6.avm;

import android.content.SharedPreferences;

final class State {
    final SharedPreferences prefs;
    final CameraTuningProfile[] profiles=new CameraTuningProfile[4];
    int id;
    boolean flip;
    int mode;
    VehicleState vehicle=VehicleState.unavailable();
    volatile Snapshot frame;

    State(SharedPreferences prefs){
        this.prefs=prefs;
        java.util.Map<String,?> before=prefs.getAll();
        java.util.Map<String,Object> safe=Preferences.clean(before);
        if(!safe.equals(before)){
            SharedPreferences.Editor e=prefs.edit().clear();
            safe.forEach((key,v)->{
                if(v instanceof Integer)e.putInt(key,(Integer)v);
                else e.putBoolean(key,(Boolean)v);
            });
            e.apply();
        }
        id=prefs.getInt("start",-1);
        if(id<0)id=prefs.getInt("last",3);
        flip=prefs.getBoolean("flip",true);
        mode=prefs.getInt("mode",2);
        for(int i=0;i<4;i++){
            CameraTuningProfile p=CameraTuningProfile.defaults();
            for(int a=0;a<7;a++)p=p.with(a,prefs.getInt(i+"/"+a,p.get(a)));
            profiles[i]=p;
        }
        int f=prefs.getInt("preset",0);
        if(f!=0)profiles[id]=profiles[id].with(0,f);
        publish();
    }
    void save(int i,CameraTuningProfile profile){
        profiles[i]=profile;
        SharedPreferences.Editor e=prefs.edit();
        for(int a=0;a<7;a++)e.putInt(i+"/"+a,profile.get(a));
        e.apply();
    }
    void publish(){frame=new Snapshot(this);}
    static final class Snapshot {
        final int id,mode;
        final double angle;
        final boolean flip,guides,balance;
        final CameraTuningProfile profile;
        Snapshot(State s){
            balance=s.prefs.getBoolean("balance",true);
            mode=s.mode;
            angle=mode==2&&s.vehicle.source!=VehicleState.Source.UNAVAILABLE?s.vehicle.steeringAngleDeg:0;
            id=s.id; flip=s.flip; guides=s.mode>0; profile=s.profiles[id];
        }
    }
}
