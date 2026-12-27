package cn.l6.avm;

// Only the camera coordinator/handler mutates this state. GL and UI consume volatile fields.
final class CameraHealth {
    static final int ERROR_CAMERA_IN_USE=1, ERROR_MAX_CAMERAS_IN_USE=2;
    static final int ACCESS_CAMERA_DISCONNECTED=2, ACCESS_CAMERA_IN_USE=4, ACCESS_MAX_CAMERAS_IN_USE=5;
    enum Status { CONNECTING, STREAMING, STALE, RECOVERING, SAMPLE_MODE, PREEMPTED }
    volatile Status status;
    volatile boolean exhausted;
    long deadline,stableSince;
    int retries;
    volatile int epoch;
    CameraHealth(boolean live){status=live?Status.CONNECTING:Status.SAMPLE_MODE;}
    static boolean isPreemptionError(int error){
        return error==ERROR_CAMERA_IN_USE||error==ERROR_MAX_CAMERAS_IN_USE;
    }
    static boolean isAccessPreemptionReason(int reason){
        return reason==ACCESS_CAMERA_DISCONNECTED
            ||reason==ACCESS_CAMERA_IN_USE
            ||reason==ACCESS_MAX_CAMERAS_IN_USE;
    }
    static boolean isPreemptionCause(Throwable t,java.util.function.ToIntFunction<Throwable> reasonOf){
        for(Throwable cur=t;cur!=null;cur=cur.getCause()){
            if(isAccessPreemptionReason(reasonOf.applyAsInt(cur)))return true;
            if(cur.getCause()==cur)break;
        }
        return false;
    }
    int start(long now){
        status=retries==0?Status.CONNECTING:Status.RECOVERING;
        deadline=now+9000;
        return ++epoch;
    }
    void frame(long now){
        if(status==Status.STALE||status==Status.SAMPLE_MODE||status==Status.PREEMPTED)return;
        if(status!=Status.STREAMING)stableSince=now;
        status=Status.STREAMING;
        deadline=now+1800;
        if(now-stableSince>=5000)retries=0;
    }
    boolean expired(long now){return deadline>0 && now>=deadline;}
    long failed(){
        ++epoch;deadline=0;status=Status.STALE;
        exhausted=retries>=5;
        return exhausted?-1:500L<<retries++;
    }
    void preempt(){
        ++epoch;deadline=0;status=Status.PREEMPTED;
        exhausted=false;
    }
}
