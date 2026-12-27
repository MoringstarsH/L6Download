package cn.l6.avm;

import android.view.*;
import static cn.l6.avm.CameraTuningProfile.*;

final class TuningGesture implements View.OnTouchListener {
    final Controls controls;
    CameraTuningProfile start;
    float x,y,span;
    int fingers;

    TuningGesture(Controls controls){this.controls=controls;}
    public boolean onTouch(View v,MotionEvent e){
        int n=e.getPointerCount(), action=e.getActionMasked();
        if(action==MotionEvent.ACTION_DOWN && e.getY()>v.getHeight()*.54)return false;
        if(!controls.tuning){
            if(action==MotionEvent.ACTION_DOWN){x=e.getX();y=e.getY();fingers=1;}
            if(n>1)fingers=0;
            if(action==MotionEvent.ACTION_UP && fingers==1){
                float dx=e.getX()-x,dy=e.getY()-y;
                if(Math.max(Math.abs(dx),Math.abs(dy))>controls.unit*.65f && Math.abs(dx)!=Math.abs(dy))
                    controls.select(Math.abs(dx)>Math.abs(dy)?(dx>0?0:1):(dy>0?2:3));
            }
            return true;
        }
        if(action==MotionEvent.ACTION_CANCEL||action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_POINTER_UP){
            fingers=0;
            return true;
        }
        float distance=n==2?(float)Math.hypot(e.getX(1)-e.getX(),e.getY(1)-e.getY()):0;
        if(action!=MotionEvent.ACTION_MOVE||n!=fingers){
            fingers=n; x=e.getX(); y=e.getY(); span=distance;
            start=controls.profile();
        }else if(n==1){
            controls.update(start.with(YAW,start.get(YAW)+Math.round((e.getX()-x)*80/v.getWidth()))
                    .with(PITCH,start.get(PITCH)+Math.round((y-e.getY())*180/v.getHeight())));
        }else if(n==2&&span>1){
            controls.update(start.with(FOV,Math.round(start.get(FOV)*span/Math.max(1,distance))));
        }
        return true;
    }
}
