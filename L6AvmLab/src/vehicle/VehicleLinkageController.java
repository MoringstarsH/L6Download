package cn.l6.avm;

import static cn.l6.avm.VehicleState.Gear.*;

final class VehicleLinkageController {
    private VehicleState.Gear last=UNKNOWN;
    private long fastSince=-1,parkSince=-1;
    private boolean ignoreSpeed,ignorePark;
    boolean standby;
    int view=-1;
    void manual(){
        view=-1;
        if(standby){
            ignoreSpeed=fastSince>=0;
            ignorePark=parkSince>=0;
            standby=false;
        }
    }
    void update(VehicleState input,long now,boolean gear,boolean speed,int threshold,boolean park){
        VehicleState s=HardwareVehicleSignalProviderStub.fresh(input,now);
        view=-1;
        if(s.source==VehicleState.Source.UNAVAILABLE){
            last=UNKNOWN;fastSince=parkSince=-1;standby=ignoreSpeed=ignorePark=false;
            return;
        }
        if(s.gear!=last){
            if(gear&&s.gear==R)view=3;
            if(gear&&last==R&&s.gear==D)view=2;
            last=s.gear;
            parkSince=-1;ignorePark=false;
        }
        if(speed&&s.speedKmh>threshold){
            if(fastSince<0)fastSince=now;
        }else{fastSince=-1;ignoreSpeed=false;}
        if(gear&&park&&s.gear==P){
            if(parkSince<0)parkSince=now;
        }else{parkSince=-1;ignorePark=false;}
        standby=(!ignoreSpeed&&fastSince>=0&&now-fastSince>=1500)
            ||(!ignorePark&&parkSince>=0&&now-parkSince>=3000);
    }
}
