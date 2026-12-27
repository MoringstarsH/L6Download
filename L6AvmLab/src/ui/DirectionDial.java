package cn.l6.avm;

import android.graphics.*;
import android.view.*;

final class DirectionDial extends View {
    final Controls ui;
    final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    final int[] order={2,1,3,0};
    DirectionDial(Controls controls){
        super(controls.getContext());
        ui=controls;
        setContentDescription("2D 方向选择");
    }
    protected void onDraw(Canvas c){
        float r=getWidth()/2f;
        c.translate(r,r);
        c.scale(r/100,r/100);
        for(int id:order){
            paint.setColor(ui.state.id==id?0xe52094ed:0x99141d28);
            c.drawArc(-99,-99,99,99,-134,88,true,paint);
            paint.setColor(Color.WHITE);
            Path arrow=new Path();
            arrow.moveTo(0,-80);arrow.lineTo(-9,-67);arrow.lineTo(9,-67);arrow.close();
            c.drawPath(arrow,paint);
            c.rotate(90);
        }
        paint.setColor(0xcc101820);
        c.drawCircle(0,0,41,paint);
        paint.setColor(Color.WHITE);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(26);
        c.drawText("2D",0,9,paint);
    }
    public boolean onTouchEvent(MotionEvent e){
        float r=getWidth()/2f,x=e.getX()-r,y=e.getY()-r;
        double d=Math.hypot(x,y);
        if(e.getAction()==MotionEvent.ACTION_DOWN&&d>r)return false;
        if(e.getAction()==MotionEvent.ACTION_UP&&d<=r&&d>r*.36)
            ui.select(Math.abs(x)>Math.abs(y)?(x<0?0:1):(y<0?2:3));
        return true;
    }
}
