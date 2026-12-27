package cn.l6.avm;

import static java.lang.Math.*;
import static cn.l6.avm.CameraTuningProfile.*;

public final class ProjectionMath {
    private final double sx,sy,k,stretch,cp,sp,cy,syaw,cr,sr,mirror,ox,oy,raw;

    public ProjectionMath(int id,double aspect,boolean flip,CameraTuningProfile p){
        double f=p.get(FOV), wide=clip((f-105)/25), ultra=clip((f-130)/10);
        double span=id<2?(1.24+.72*wide)/max(1,aspect):min(1.42,(1.24+.54*wide+.18*ultra)/max(1,aspect));
        // Interpolate the measured rear horizon, including the extra lift at 140°.
        double tilt=id==3?.705+.185*wide-(.075+toRadians(5))*ultra-atan(span):id==2?.18:.045;
        sx=tan(toRadians(f*.5));
        sy=(id==3?span-ultra*max(0,span-1.32):span)*min(1,sx/tan(toRadians(52.5)));
        k=.90*wide+.14*ultra;
        stretch=id<2?.12*wide:.18*wide;
        double pitch=tilt-toRadians(p.get(PITCH)*.5);
        double yaw=toRadians(p.get(YAW)*.5), roll=toRadians(p.get(ROLL)*.5);
        cp=cos(pitch); sp=sin(pitch); cy=cos(yaw); syaw=sin(yaw); cr=cos(roll); sr=sin(roll);
        mirror=id==3&&flip?-1:1;
        ox=p.get(X)*.02; oy=p.get(Y)*.02; raw=1-p.get(CORRECTION)*.01;
    }
    static double clip(double x){return max(0,min(1,x));}
    // Blend toward a wider fisheye view, preserving monotonicity even at 120%.
    // d(angle)/da = 1 + 0.48 * raw * cos(2a), always positive.
    private double angle(double r){
        double a=atan(r);
        return a+raw*.24*sin(2*a);
    }
    public void ray(double u,double v,double[] out){
        double x=(2*u-1-ox)*mirror;
        x=sx*(k<1e-6?x:tan(k*x)/tan(k));
        double y=(2*v-1-oy)*sy*sqrt(1+stretch*x*x);
        double r=hypot(x,y), scale=r<1e-10?1:tan(angle(r))/r;
        double a=(cr*x-sr*y)*scale, b=(sr*x+cr*y)*scale;
        double z=cp-sp*b;
        out[0]=cy*a+syaw*z; out[1]=cp*b+sp; out[2]=cy*z-syaw*a;
    }
    // Inverse projection for the static ground markings.
    public boolean screen(double X,double Y,double Z,double[] out){
        double a=cy*X-syaw*Z,z=syaw*X+cy*Z,b=cp*Y-sp*z;
        z=cp*z+sp*Y;
        if(z<=0)return false;
        double x=(cr*a+sr*b)/z,y=(-sr*a+cr*b)/z;
        double r=hypot(x,y);
        if(raw!=0 && r>1e-10){
            double lo=0,hi=32,target=atan(r);
            for(int i=0;i<18;i++){
                double mid=(lo+hi)*.5;
                if(angle(mid)<target)lo=mid;else hi=mid;
            }
            x*=hi/r; y*=hi/r;
        }
        out[0]=.5+.5*(ox+mirror*(k<1e-6?x/sx:atan(x*tan(k)/sx)/k));
        out[1]=.5+.5*(oy+y/sy/sqrt(1+stretch*x*x));
        return true;
    }
    // Smoothly compress the last few percent of a main-view sample instead of
    // repeating an entire row or column outside the finite camera image.
    static double edge(double x){
        if(x<.055)return .001+.054*exp((x-.055)/.054);
        if(x>.945)return 1-edge(1-x);
        return x;
    }
    static void mainSample(double[] c,double X,double Y,double Z,float[] out){
        double r=hypot(X,Y)+1e-12,t=atan2(r,Z);
        // Do not extrapolate the calibration polynomial behind the lens.
        if(t>1.42)t=1.42+.22*tanh((t-1.42)/.22);
        double f=radial(c,t)/r;
        out[2]=(float)edge((c[2]+.5+c[0]*X*f)/1280);
        out[3]=(float)edge((c[3]+.5+c[1]*Y*f)/800);
    }
    static double radial(double[] c,double t){
        double a=t*t;
        return t*(1+a*(c[4]+a*(c[5]+a*(c[6]+a*c[7]))));
    }
    static void sample(double[] c,double X,double Y,double Z,float[] out){
        double r=hypot(X,Y)+1e-12,t=atan2(r,Z);
        double f=radial(c,t)/r;
        out[2]=(float)clip((c[2]+.5+c[0]*X*f)/1280);
        out[3]=(float)clip((c[3]+.5+c[1]*Y*f)/800);
    }
}
