package cn.l6.avm;

import static java.lang.Math.*;

// Ground coordinates in metres, +x right, +distance in the direction of travel.
// Origin for each path is the centre of the corresponding axle at t=0.
// Calibration ground plane anchors (mm): vehicle centre (2600, 3975),
// bumpers at y=1640 (front) / y=6310 (rear), axles spaced by exact 2752 mm wheelbase
// at y=2599 (front axle) and y=5351 (rear axle), overhang = 959 mm each end.
public final class AckermannTrajectory {
    public static final double CENTER_X_MM=2600.0, CENTER_Y_MM=3975.0;
    public static final double FRONT_BUMPER_Y_MM=1640.0, REAR_BUMPER_Y_MM=6310.0;
    public static final double FRONT_AXLE_Y_MM=CENTER_Y_MM-1376.0, REAR_AXLE_Y_MM=CENTER_Y_MM+1376.0;
    public static final double FRONT_OVERHANG_MM=FRONT_AXLE_Y_MM-FRONT_BUMPER_Y_MM;
    public static final double REAR_OVERHANG_MM=REAR_BUMPER_Y_MM-REAR_AXLE_Y_MM;
    public final double wheelbase,track,width,ratio,gain;
    public AckermannTrajectory(){this(2.752,1.624,1.875,16.0,1.0);}
    public AckermannTrajectory(double wheelbase,double track,double width,double ratio,double gain){
        if(!Double.isFinite(wheelbase+track+width+ratio+gain)||wheelbase<=0||track<=0||width<track||ratio<=0||gain<=0)
            throw new IllegalArgumentException("vehicle geometry");
        this.wheelbase=wheelbase;this.track=track;this.width=width;this.ratio=ratio;this.gain=gain;
    }
    public double curvature(double steering){
        if(!Double.isFinite(steering)||abs(steering)<.5)return 0;
        double a=min(540,abs(steering));
        // Ease the first half degree above the dead zone.
        double input=copySign(a*min(1,(a-.5)*2),steering);
        return tan(toRadians(max(-65,min(65,input*gain/ratio))))/wheelbase;
    }
    public double[] center(double steering,boolean reverse){
        double k=curvature(steering);
        return k==0?null:new double[]{1/k,reverse?0:-wheelbase};
    }
    public void point(double k,boolean reverse,double lateral,double travel,double[] out){
        if(k==0){out[0]=lateral;out[1]=travel;return;}
        double angle=(reverse?-travel:travel)*k;
        double sin=sin(angle),half=sin(angle*.5),oneMinusCos=2*half*half;
        double axle=reverse?0:wheelbase;
        out[0]=lateral+(1/k-lateral)*oneMinusCos+axle*sin;
        out[1]=(reverse?-1:1)*((1/k-lateral)*sin-axle*oneMinusCos);
    }
    public double[] wheel(double steering,boolean reverse,boolean right,double travel){
        double[] result=new double[2];
        point(curvature(steering),reverse,(right?1:-1)*track*.5,travel,result);
        return result;
    }
    // Maps axle-origin wheel travel (mm) into the 6600x9000 factory ground plane (mm),
    // anchoring front and rear paths to the exact 2752 mm wheelbase axles.
    public void groundPoint(boolean reverse,double k,double lateralMm,double travelFromAxleMm,double[] outMm){
        point(k,reverse,lateralMm*.001,travelFromAxleMm*.001,outMm);
        outMm[0]=CENTER_X_MM+outMm[0]*1000.0;
        outMm[1]=reverse?REAR_AXLE_Y_MM+outMm[1]*1000.0:FRONT_AXLE_Y_MM-outMm[1]*1000.0;
    }
}
