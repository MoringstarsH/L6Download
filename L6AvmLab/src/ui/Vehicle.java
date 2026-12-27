package cn.l6.avm;

import android.content.Context;
import android.graphics.*;
import android.view.View;

// Coordinates use the same 6600 x 9000 ground plane as the factory bird view.
final class Vehicle extends View {
    final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
    Vehicle(Context context){super(context);}
    void rounded(Canvas c,int color,float x,float y,float w,float h,float r){
        p.setColor(color);c.drawRoundRect(x,y,x+w,y+h,r,r,p);
    }
    void glass(Canvas c,int top,int bottom,int a,int b){
        Path g=new Path();
        g.moveTo(-a,top);g.quadTo(0,top-150,a,top);
        g.lineTo(b,bottom);g.quadTo(0,bottom-85,-b,bottom);g.close();
        p.setShader(new LinearGradient(0,top,0,bottom,0xff42546a,0xff0d1825,Shader.TileMode.CLAMP));
        p.setColor(Color.WHITE);c.drawPath(g,p);p.setShader(null);
    }
    protected void onDraw(Canvas c){
        int h=Math.round(getHeight()*.46f),mid=getWidth()-2*Math.round(getWidth()*.37f);
        int mw=Math.max(mid,(h*11+14)/15),mh=Math.max(h,(mid*15+10)/11);
        c.translate(getWidth()*.5f,getHeight()-h*.5f);
        c.scale(mw/6600f,mh/9000f);c.translate(0,-25);
        for(int i=7;i>0;i--)rounded(c,0x18000000,-934-i*21,-2340-i*17,1868+i*42,4680+i*34,410);
        for(int side:new int[]{-1,1}){
            c.save();c.scale(side,1);
            for(int y:new int[]{-1510,1440}){
                rounded(c,0xff02060c,812,y-335,180,670,65);
                rounded(c,0xff59cbff,936,y-230,38,460,18);
            }
            rounded(c,0xff627890,832,-1030,296,162,74);
            rounded(c,0xffd5e7f1,888,-1045,241,82,41);
            c.restore();
        }
        Path body=new Path();
        body.moveTo(0,-2370);
        body.cubicTo(890,-2360,895,-2200,911,-1390);
        body.lineTo(895,1850);body.cubicTo(875,2340,674,2340,0,2360);
        body.cubicTo(-674,2340,-875,2340,-895,1850);
        body.lineTo(-911,-1390);body.cubicTo(-895,-2200,-890,-2360,0,-2370);
        p.setColor(Color.WHITE);
        p.setShader(new LinearGradient(-910,0,910,0,
                new int[]{0xff738295,0xffeaf2f8,0xffb4c4d5,0xfff5fbff,0xff758ba1},
                new float[]{0,.13f,.47f,.83f,1},Shader.TileMode.CLAMP));
        c.drawPath(body,p);p.setShader(null);
        rounded(c,0xcc172534,-792,-1160,1584,2820,360);
        glass(c,-1280,-520,728,608);
        glass(c,1110,1770,601,716);
        rounded(c,0xff879caf,-646,-585,1292,1750,192);
        rounded(c,0xff132231,-606,-546,1212,1664,166);
        rounded(c,0xff27394d,-568,-510,1136,693,130);
        rounded(c,0xff1b2c40,-568,215,1136,856,130);
        for(int s:new int[]{-1,1}){
            c.save();c.scale(s,1);
            c.rotate(16,480,-2120);
            rounded(c,0xff30455d,268,-2190,530,144,67);
            rounded(c,0xffaff6ff,300,-2174,480,67,32);
            c.restore();
        }
        rounded(c,0xffaa233a,-742,2040,1484,95,47);
        rounded(c,0xffff7776,-695,2056,1390,34,16);
    }
}
