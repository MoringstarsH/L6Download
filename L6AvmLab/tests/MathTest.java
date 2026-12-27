package cn.l6.avm;

import static cn.l6.avm.CameraTuningProfile.*;

public final class MathTest {
    static double[] ray(CameraTuningProfile p,double u,double v){
        double[] r=new double[3];
        new ProjectionMath(2,1.39,false,p).ray(u,v,r);
        return r;
    }
    public static void main(String[] args){
        CameraTuningProfile base=defaults();
        for(int a=0;a<7;a++){
            assert base.with(a,-999).get(a)==min(a);
            assert base.with(a,999).get(a)==min(a)+range(a);
            assert defaults().get(a)==(a==0?130:a==1?100:0);
        }
        double last=-1;
        for(int f=80;f<=150;f++){
            double[] r=ray(base.with(FOV,f),1,.5);
            assert r[0]>last;
            last=r[0];
        }
        last=Double.POSITIVE_INFINITY;
        for(int k=0;k<=120;k++){
            double[] r=ray(base.with(CORRECTION,k),.75,.5);
            assert r[0]<last;
            last=r[0];
        }
        assert ray(base.with(PITCH,2),.5,.5)[1]<ray(base,.5,.5)[1];
        assert ray(base.with(YAW,2),.5,.5)[0]>0;
        assert ray(base.with(ROLL,2),.8,.5)[1]>ray(base,.8,.5)[1];
        assert ray(base.with(X,3),.5,.5)[0]<0;
        assert ray(base.with(Y,3),.5,.5)[1]<ray(base,.5,.5)[1];
        for(int id=0;id<4;id++)for(int k:new int[]{0,80,100,120}){
            ProjectionMath m=new ProjectionMath(id,1.39,true,base.with(CORRECTION,k).with(PITCH,12)
                .with(YAW,-18).with(ROLL,10).with(X,7).with(Y,-10));
            for(int x=0;x<=10;x++)for(int y=0;y<=10;y++){
                double[] r=new double[3], uv=new double[2];
                m.ray(x*.1,y*.1,r);
                assert m.screen(r[0],r[1],r[2],uv);
                assert Math.abs(uv[0]-x*.1)<.001 && Math.abs(uv[1]-y*.1)<.001;
            }
        }
        System.out.println("PASS profiles, FOV, correction, axes, mirror, 1936 inverse projections");
    }
}
