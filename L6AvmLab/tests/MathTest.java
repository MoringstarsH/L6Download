package cn.l6.avm;

import static cn.l6.avm.CameraTuningProfile.*;

public final class MathTest {
    static int checks;
    static void verify(boolean pass){checks++;if(!pass)throw new AssertionError("math "+checks);}
    static double[] ray(CameraTuningProfile p,double u,double v){
        double[] r=new double[3];
        new ProjectionMath(2,1.39,false,p).ray(u,v,r);
        return r;
    }
    public static void main(String[] args){
        CameraTuningProfile base=defaults();
        for(int a=0;a<7;a++){
            verify(base.with(a,-999).get(a)==min(a));
            verify(base.with(a,999).get(a)==min(a)+range(a));
            verify(defaults().get(a)==(a==0?130:a==1?100:0));
        }
        double last=-1;
        for(int f=80;f<=150;f++){
            double[] r=ray(base.with(FOV,f),1,.5);
            verify(r[0]>last);
            last=r[0];
        }
        last=Double.POSITIVE_INFINITY;
        for(int k=0;k<=120;k++){
            double[] r=ray(base.with(CORRECTION,k),.75,.5);
            verify(r[0]<last);
            last=r[0];
        }
        verify(ray(base.with(PITCH,2),.5,.5)[1]<ray(base,.5,.5)[1]);
        verify(ray(base.with(YAW,2),.5,.5)[0]>0);
        verify(ray(base.with(ROLL,2),.8,.5)[1]>ray(base,.8,.5)[1]);
        verify(ray(base.with(X,3),.5,.5)[0]<0);
        verify(ray(base.with(Y,3),.5,.5)[1]<ray(base,.5,.5)[1]);
        for(int id=0;id<4;id++)for(int k:new int[]{0,80,100,120}){
            ProjectionMath m=new ProjectionMath(id,1.39,true,base.with(CORRECTION,k).with(PITCH,12)
                .with(YAW,-18).with(ROLL,10).with(X,7).with(Y,-10));
            for(int x=0;x<=10;x++)for(int y=0;y<=10;y++){
                double[] r=new double[3], uv=new double[2];
                m.ray(x*.1,y*.1,r);
                verify(m.screen(r[0],r[1],r[2],uv));
                verify(Math.abs(uv[0]-x*.1)<.001 && Math.abs(uv[1]-y*.1)<.001);
            }
        }
        double[] c={309,308,642,402,.116,-.0154,.0048,-.00148};
        for(int id=0;id<4;id++)for(int mask=0;mask<128;mask++){
            CameraTuningProfile extreme=base;
            for(int a=0;a<7;a++)extreme=extreme.with(a,min(a)+((mask>>a)&1)*range(a));
            ProjectionMath m=new ProjectionMath(id,1.39,true,extreme);
            double[] r=new double[3];
            float[] uv=new float[4];
            for(int x=0;x<=10;x++)for(int y=0;y<=10;y++){
                m.ray(x*.1,y*.1,r);
                ProjectionMath.mainSample(c,r[0],r[1],r[2],uv);
                verify(uv[2]>0 && uv[2]<1 && uv[3]>0 && uv[3]<1);
            }
        }
        System.out.println("PASS 61952 extreme UV samples");
        last=0;
        for(int i=-2000;i<=2000;i++){
            double x=i/1000.,w=Feather.weight(x);
            verify(w>=last && w<=1 && Math.abs(w+Feather.weight(-x)-1)<1e-12);
            last=w;
        }
        verify(Feather.weight(0)==.5 && Feather.weight(-1)==0 && Feather.weight(1)==1);
        System.out.println("PASS 4001 feather pairs, sum=1");
        for(int axis=PITCH;axis<=Y;axis++){
            last=Double.NEGATIVE_INFINITY;
            for(int tick=min(axis);tick<=min(axis)+range(axis);tick++){
                double[] r=ray(base.with(axis,tick),axis==ROLL?.75:.5,.5);
                double value=axis==YAW?r[0]:axis==ROLL?r[1]:axis==X?-r[0]:-r[1];
                verify(value>last);last=value;
            }
        }
        System.out.println("PASS "+checks+" math checks");
        System.out.println("PASS profiles, FOV, correction, axes, mirror, 1936 inverse projections");
    }
}
