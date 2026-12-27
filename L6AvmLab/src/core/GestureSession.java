package cn.l6.avm;

import static cn.l6.avm.CameraTuningProfile.*;

// Pure-Java gesture state machine for upper-half swipe and tuning gestures.
// Locks both mode (tuning vs swipe) and target camera index on ACTION_DOWN;
// any mid-gesture mode/camera drift or explicit cancel invalidates the stream
// until the next fresh ACTION_DOWN.
final class GestureSession {
    static final int DOWN=0, UP=1, MOVE=2, CANCEL=3, POINTER_DOWN=5, POINTER_UP=6;

    interface Sink {
        void onSwipeSelect(int directionId);
        void onTuneCamera(int lockedCameraIndex,CameraTuningProfile profile);
    }

    boolean active;
    boolean cancelled;
    boolean lockedTuningMode;
    int lockedCameraIndex=-1;
    CameraTuningProfile startProfile;
    float startX,startY,startSpan;
    int fingers;

    void cancel(){
        active=false;
        cancelled=true;
        fingers=0;
        startProfile=null;
    }

    boolean onEvent(int action,int pointerCount,float x,float y,float distance,
                    int width,int height,int unit,
                    boolean currentTuning,int currentCameraIndex,
                    CameraTuningProfile currentProfile,Sink sink){
        if(width<=0||height<=0)return false;
        if(action==DOWN){
            if(y>height*.54f){
                cancel();
                return false;
            }
            active=true;
            cancelled=false;
            lockedTuningMode=currentTuning;
            lockedCameraIndex=currentCameraIndex;
            startProfile=currentProfile;
            startX=x;
            startY=y;
            startSpan=0;
            fingers=1;
            return true;
        }
        if(cancelled||!active)return true;
        if(currentTuning!=lockedTuningMode||currentCameraIndex!=lockedCameraIndex){
            cancel();
            return true;
        }
        if(action==CANCEL){
            cancel();
            return true;
        }
        if(!lockedTuningMode){
            if(pointerCount>1){
                cancel();
                return true;
            }
            if(action==UP&&fingers==1){
                float dx=x-startX,dy=y-startY;
                active=false;
                fingers=0;
                if(Math.max(Math.abs(dx),Math.abs(dy))>unit*.65f && Math.abs(dx)!=Math.abs(dy)){
                    sink.onSwipeSelect(Math.abs(dx)>Math.abs(dy)?(dx>0?0:1):(dy>0?2:3));
                }
            }
            return true;
        }
        if(action==UP){
            active=false;
            fingers=0;
            startProfile=null;
            return true;
        }
        if(action==POINTER_UP){
            fingers=0;
            return true;
        }
        if(action!=MOVE||pointerCount!=fingers){
            fingers=pointerCount;
            startX=x;
            startY=y;
            startSpan=distance;
            startProfile=currentProfile;
        }else if(pointerCount==1&&startProfile!=null){
            CameraTuningProfile next=startProfile
                .with(YAW,startProfile.get(YAW)+Math.round((x-startX)*80/width))
                .with(PITCH,startProfile.get(PITCH)+Math.round((startY-y)*180/height));
            sink.onTuneCamera(lockedCameraIndex,next);
        }else if(pointerCount==2&&startSpan>1&&startProfile!=null){
            CameraTuningProfile next=startProfile
                .with(FOV,Preferences.pinch(startProfile.get(FOV),startSpan,distance));
            sink.onTuneCamera(lockedCameraIndex,next);
        }
        return true;
    }
}
