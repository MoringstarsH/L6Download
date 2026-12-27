package cn.l6.avm;

import android.graphics.*;
import android.os.SystemClock;
import android.view.View;

final class RadarView extends View {
    final State state;
    final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    final int[] colors={0xaaa6bac8,0xff40d8ea,0xffffac21,0xffff3b39};
    RadarView(Surround host){
        super(host);state=host.state;
        paint.setStrokeCap(Paint.Cap.ROUND);
    }
    protected void onDraw(Canvas c){
        VehicleState s=state.vehicle;
        int near=Radar.nearest(s);
        if(near<0)return;
        int h=Math.round(getHeight()*.46f),mid=getWidth()-2*Math.round(getWidth()*.37f);
        float scale=Math.max(mid/6600f,h/9000f);
        c.save();
        c.translate(getWidth()*.5f,getHeight()-h*.5f-scale*25);
        c.scale(scale,scale);
        paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(54);
        int pulse=(int)(200+55*Math.sin(SystemClock.elapsedRealtime()*.007));
        for(int i=0;i<8;i++){
            int level=Radar.level(s.radar(i));
            if(level<0)continue;
            c.save();
            if(i>=4)c.scale(1,-1);
            for(int j=0;j<3;j++){
                float r=1590+j*184;
                paint.setColor(colors[level]);
                paint.setAlpha((level==3?pulse:level==0?112:245)-j*34);
                c.drawArc(-r,-1100-r,r,-1100+r,-132+(i%4)*21,17,false,paint);
            }
            c.restore();
        }
        c.restore();
        if(s.radar(near)<=40){
            paint.setStyle(Paint.Style.FILL);
            float u=getWidth()/13f;
            paint.setColor(Color.argb(pulse,183,27,25));
            c.drawRoundRect(0,u*3,u*3.1f,u*3.85f,u*.18f,u*.18f,paint);
            paint.setColor(Color.WHITE);paint.setTextSize(u*.32f);paint.setTextAlign(Paint.Align.CENTER);
            c.drawText((near<4?"前方 ":"后方 ")+s.radar(near)+" cm",u*1.55f,u*3.55f,paint);
            postInvalidateDelayed(65);
        }
    }
}
