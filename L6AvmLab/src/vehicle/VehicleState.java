package cn.l6.avm;

import java.util.Arrays;

public final class VehicleState {
    public enum Source { MOCK, HARDWARE, UNAVAILABLE }
    public enum Gear { P,R,N,D,UNKNOWN }
    public final Gear gear;
    public final Source source;
    public final double speedKmh,steeringAngleDeg;
    public final long timestampMs;
    private final int[] radarCm=new int[8];

    public VehicleState(Gear gear,double speed,double angle,int[] radar,Source source,long timestamp){
        boolean valid=source!=null&&source!=Source.UNAVAILABLE&&gear!=null&&gear!=Gear.UNKNOWN
            &&Double.isFinite(speed)&&speed>=0&&speed<=300&&Double.isFinite(angle);
        this.source=valid?source:Source.UNAVAILABLE;
        this.gear=valid?gear:Gear.UNKNOWN;
        speedKmh=valid?speed:0;
        steeringAngleDeg=valid?Math.max(-540,Math.min(540,angle)):0;
        timestampMs=timestamp;
        Arrays.fill(radarCm,-1);
        if(valid&&radar!=null)for(int i=0;i<Math.min(radar.length,8);i++)
            if(radar[i]>0&&radar[i]<=500)radarCm[i]=radar[i];
    }
    public int radar(int i){return radarCm[i];}
    public int[] radarCm(){return radarCm.clone();}
    public boolean sameTelemetry(VehicleState other){
        if(this==other)return true;
        if(other==null||source!=other.source||gear!=other.gear)return false;
        if(Double.compare(speedKmh,other.speedKmh)!=0||Double.compare(steeringAngleDeg,other.steeringAngleDeg)!=0)return false;
        return Arrays.equals(radarCm,other.radarCm);
    }
    public static VehicleState unavailable(){return new VehicleState(null,0,0,null,Source.UNAVAILABLE,0);}
}
