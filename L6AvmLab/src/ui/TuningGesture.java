package cn.l6.avm;

import android.view.*;

final class TuningGesture implements View.OnTouchListener {
    final Controls controls;
    final GestureSession session=new GestureSession();
    final GestureSession.Sink sink;

    TuningGesture(Controls controls){
        this.controls=controls;
        sink=new GestureSession.Sink(){
            public void onSwipeSelect(int directionId){controls.select(directionId);}
            public void onTuneCamera(int lockedCameraIndex,CameraTuningProfile profile){
                controls.updateFor(lockedCameraIndex,profile);
            }
        };
    }
    void cancelActiveGesture(){
        session.cancel();
    }
    public boolean onTouch(View v,MotionEvent e){
        int n=e.getPointerCount(), action=e.getActionMasked();
        float distance=n==2?(float)Math.hypot(e.getX(1)-e.getX(),e.getY(1)-e.getY()):0;
        return session.onEvent(action,n,e.getX(),e.getY(),distance,
            v.getWidth(),v.getHeight(),controls.unit,
            controls.tuning,controls.state.id,controls.profile(),sink);
    }
}
