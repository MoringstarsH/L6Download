package cn.l6.avm;

// Synchronized pure-Java state coordinator shared by CameraRig (camera thread),
// Engine (GL thread), and Surround (main thread). Tracks in-flight openCamera()
// calls for bounded leak-free teardown, full-group preemption yield, and
// per-channel monotonic session/frame epochs.
final class CameraRigCoordinator {
    static final long DRAIN_TIMEOUT_MS=2500L;
    final CameraHealth[] health=new CameraHealth[4];
    final boolean[] opening=new boolean[4];
    final int[] sessionEpoch=new int[4];
    final int[] acceptingEpoch=new int[4];
    final int[] pendingFrameEpoch=new int[4];
    final long[] seenTimestamp=new long[4];
    final boolean live;
    int inFlightOpens;
    boolean stopped,closing,preempted,released;

    CameraRigCoordinator(boolean live){
        this.live=live;
        for(int i=0;i<4;i++){
            health[i]=new CameraHealth(live);
            if(!live){
                sessionEpoch[i]=1;
                acceptingEpoch[i]=1;
            }
        }
    }
    synchronized int beginOpen(int i,long now){
        if(stopped||closing||preempted)return -1;
        invalidateChannelLocked(i);
        int token=health[i].start(now);
        opening[i]=true;
        inFlightOpens++;
        return token;
    }
    synchronized boolean onOpenArrived(int i,int token){
        settleOpenLocked(i);
        return isSessionValidLocked(i,token);
    }
    synchronized void onOpenTerminated(int i){
        settleOpenLocked(i);
    }
    synchronized boolean isSessionValid(int i,int token){
        return isSessionValidLocked(i,token);
    }
    synchronized int activateSession(int i,int token){
        if(!isSessionValidLocked(i,token))return 0;
        pendingFrameEpoch[i]=0;
        seenTimestamp[i]=0;
        acceptingEpoch[i]=sessionEpoch[i];
        return acceptingEpoch[i];
    }
    synchronized boolean onFrameAvailable(int i){
        if(stopped||closing)return false;
        int active=acceptingEpoch[i];
        // Tag active frames with their exact session epoch; tag pre-activation frames
        // with -1 so GL drains the BufferQueue without marking the channel live.
        pendingFrameEpoch[i]=active>0?active:-1;
        return true;
    }
    synchronized int consumePendingFrame(int i){
        int epoch=pendingFrameEpoch[i];
        pendingFrameEpoch[i]=0;
        return epoch;
    }
    synchronized boolean acceptRenderedFrame(int i,int frameEpoch,long now){
        if(stopped||closing||preempted)return false;
        if(frameEpoch>0 && frameEpoch==acceptingEpoch[i]){
            seenTimestamp[i]=now;
            return true;
        }
        return false;
    }
    synchronized void clearSeen(int i){
        seenTimestamp[i]=0;
    }
    synchronized long seen(int i){
        return seenTimestamp[i];
    }
    synchronized boolean isRenderable(int i){
        if(stopped||preempted||seenTimestamp[i]<=0||acceptingEpoch[i]<=0)return false;
        CameraHealth.Status s=health[i].status;
        return s!=CameraHealth.Status.STALE && s!=CameraHealth.Status.PREEMPTED;
    }
    synchronized long failChannel(int i,int token){
        if(!isSessionValidLocked(i,token))return -2;
        invalidateChannelLocked(i);
        return health[i].failed();
    }
    synchronized boolean preemptAll(){
        if(stopped||preempted)return false;
        preempted=true;
        for(int i=0;i<4;i++){
            invalidateChannelLocked(i);
            health[i].preempt();
        }
        notifyAll();
        return true;
    }
    synchronized boolean requestClose(){
        stopped=true;
        closing=true;
        for(int i=0;i<4;i++)invalidateChannelLocked(i);
        notifyAll();
        return inFlightOpens==0;
    }
    synchronized boolean canFinishRelease(){
        return (stopped||closing)&&!released&&inFlightOpens==0;
    }
    synchronized boolean tryMarkReleased(){
        if(released)return false;
        released=true;
        notifyAll();
        return true;
    }
    synchronized int inFlightCount(){return inFlightOpens;}
    synchronized boolean isStopped(){return stopped||closing;}
    synchronized boolean isPreempted(){return preempted;}
    synchronized boolean awaitInFlightDrained(long timeoutMs){
        long end=System.nanoTime()+Math.max(0,timeoutMs)*1_000_000L;
        while(inFlightOpens>0){
            long leftNs=end-System.nanoTime();
            if(leftNs<=0)return false;
            try{
                wait(leftNs/1_000_000L,(int)(leftNs%1_000_000L));
            }catch(InterruptedException e){
                Thread.currentThread().interrupt();
                return inFlightOpens==0;
            }
        }
        return true;
    }
    private boolean isSessionValidLocked(int i,int token){
        return !stopped&&!closing&&!preempted&&health[i].epoch==token;
    }
    private void invalidateChannelLocked(int i){
        sessionEpoch[i]++;
        acceptingEpoch[i]=0;
        pendingFrameEpoch[i]=0;
        seenTimestamp[i]=0;
    }
    private void settleOpenLocked(int i){
        opening[i]=false;
        if(inFlightOpens>0)inFlightOpens--;
        notifyAll();
    }
}
