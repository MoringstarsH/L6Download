package cn.l6.avm;

import android.graphics.*;
import android.os.SystemClock;
import android.view.View;

final class RadarView extends View {
    final State state;
    final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    final int[] colors={0xaaa6bac8,0xff40d8ea,0xffffac21,0xffff3b39};
    int cachedZone=-1, cachedDist=-1;
    String cachedAlert="";
    RadarView(Surround host){
        super(host);state=host.state;
        paint.setStrokeCap(Paint.Cap.ROUND);
    }
    protected void onDraw(Canvas c){
        if(getWidth()<=0||getHeight()<=0)return;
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
        int dist=s.radar(near);
        if(dist<=40){
            int zone=near<4?0:1;
            if(zone!=cachedZone||dist!=cachedDist){
                cachedZone=zone;cachedDist=dist;
                cachedAlert=(zone==0?"前方 ":"后方 ")+dist+" cm";
            }
            float u=Math.max(1f,Math.min(getWidth()/13f,getHeight()/17f));
            float left=u*.25f, top=u*2.95f, right=left+u*3.1f, bottom=top+u*.85f, rad=u*.22f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.argb(pulse,183,27,25));
            c.drawRoundRect(left,top,right,bottom,rad,rad,paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1.5f,u*.025f));
            paint.setColor(Color.argb(Math.min(255,pulse),255,168,168));
            c.drawRoundRect(left,top,right,bottom,rad,rad,paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.WHITE);paint.setTextSize(u*.32f);paint.setTextAlign(Paint.Align.CENTER);
            c.drawText(cachedAlert,(left+right)*.5f,top+u*.54f,paint);
            postInvalidateDelayed(65);
        }
    }
}
