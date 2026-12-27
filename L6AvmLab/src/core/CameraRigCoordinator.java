package cn.l6.avm;

// Synchronized pure-Java state coordinator shared by CameraRig (camera callback thread),
// Engine (GL thread), and Surround (main thread). Tracks per-ID pending open tokens,
// releaseLoopDone + glPaused teardown gates, process-level preemption latching, and
// per-session capture-timestamp frame epoch isolation.
final class CameraRigCoordinator {
    static final long DRAIN_TIMEOUT_MS=2500L;
    final PreemptionGate gate;
    final int gateGeneration;
    final CameraHealth[] health=new CameraHealth[4];
    final boolean[] opening=new boolean[4];
    final int[] pendingOpenToken=new int[4];
    final boolean[] retryDeferred=new boolean[4];
    final int[] sessionEpoch=new int[4];
    final int[] acceptingEpoch=new int[4];
    final int[] activeToken=new int[4];
    final long[] sessionFirstFrameNs=new long[4];
    final int[] pendingFrameEpoch=new int[4];
    final long[] seenTimestamp=new long[4];
    final boolean live;
    int inFlightOpens;
    boolean stopped,closing,preempted,releaseLoopDone,glPaused,released;

    CameraRigCoordinator(boolean live){this(live,PreemptionGate.global());}
    CameraRigCoordinator(boolean live,PreemptionGate gate){
        this.live=live;
        this.gate=gate;
        this.gateGeneration=gate.generation();
        for(int i=0;i<4;i++){
            health[i]=new CameraHealth(live);
            sessionFirstFrameNs[i]=live?Long.MIN_VALUE:0L;
            if(!live){
                sessionEpoch[i]=1;
                acceptingEpoch[i]=1;
            }
        }
    }
    synchronized int beginOpen(int i,long now){
        if(stopped||closing||preempted||gate.isPreempted()||gate.generation()!=gateGeneration)return -1;
        // Refuse duplicate openCamera on the same camera ID while an earlier open is still pending.
        if(pendingOpenToken[i]!=0){
            retryDeferred[i]=true;
            return -1;
        }
        retryDeferred[i]=false;
        invalidateChannelLocked(i);
        int token=health[i].start(now);
        opening[i]=true;
        pendingOpenToken[i]=token;
        inFlightOpens++;
        return token;
    }
    synchronized boolean onOpenArrived(int i,int token){
        settleOpenLocked(i,token);
        return isSessionValidLocked(i,token);
    }
    synchronized boolean onOpenTerminated(int i,int token){
        settleOpenLocked(i,token);
        boolean shouldRetry=retryDeferred[i]&&!stopped&&!closing&&!preempted
            &&!gate.isPreempted()&&gate.generation()==gateGeneration
            &&!health[i].exhausted&&pendingOpenToken[i]==0;
        if(shouldRetry)retryDeferred[i]=false;
        return shouldRetry;
    }
    synchronized boolean consumeDeferredRetry(int i){
        if(!retryDeferred[i]||stopped||closing||preempted
            ||gate.isPreempted()||gate.generation()!=gateGeneration
            ||health[i].exhausted||pendingOpenToken[i]!=0)return false;
        retryDeferred[i]=false;
        return true;
    }
    synchronized boolean hasPendingOpen(int i){return pendingOpenToken[i]!=0;}
    synchronized boolean isSessionValid(int i,int token){
        return isSessionValidLocked(i,token);
    }
    synchronized int activateSession(int i,int token){
        if(!isSessionValidLocked(i,token))return 0;
        pendingFrameEpoch[i]=0;
        seenTimestamp[i]=0;
        acceptingEpoch[i]=sessionEpoch[i];
        activeToken[i]=token;
        sessionFirstFrameNs[i]=live?Long.MIN_VALUE:0L;
        return acceptingEpoch[i];
    }
    synchronized void recordCaptureStarted(int i,int token,int epoch,long timestampNs){
        if(!isSessionValidLocked(i,token)||acceptingEpoch[i]!=epoch)return;
        if(sessionFirstFrameNs[i]==Long.MIN_VALUE){
            sessionFirstFrameNs[i]=timestampNs;
        }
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
    synchronized int tokenForEpoch(int i,int frameEpoch){
        if(frameEpoch>0 && frameEpoch==acceptingEpoch[i])return activeToken[i];
        return -1;
    }
    synchronized boolean acceptRenderedFrame(int i,int frameEpoch,long surfaceTimestampNs,long now){
        if(stopped||closing||preempted||gate.isPreempted())return false;
        if(frameEpoch<=0||frameEpoch!=acceptingEpoch[i])return false;
        if(live){
            long firstNs=sessionFirstFrameNs[i];
            if(firstNs==Long.MIN_VALUE)return false;
            if(firstNs>0&&surfaceTimestampNs<firstNs)return false;
        }
        seenTimestamp[i]=now;
        return true;
    }
    synchronized void clearSeen(int i){
        seenTimestamp[i]=0;
    }
    synchronized long seen(int i){
        return seenTimestamp[i];
    }
    synchronized boolean isRenderable(int i){
        if(stopped||preempted||gate.isPreempted()||seenTimestamp[i]<=0||acceptingEpoch[i]<=0)return false;
        CameraHealth.Status s=health[i].status;
        return s!=CameraHealth.Status.STALE && s!=CameraHealth.Status.PREEMPTED;
    }
    synchronized long failChannel(int i,int token){
        if(!isSessionValidLocked(i,token))return -2;
        invalidateChannelLocked(i);
        return health[i].failed();
    }
    synchronized boolean preemptAll(){
        if(preempted)return false;
        preempted=true;
        for(int i=0;i<4;i++){
            retryDeferred[i]=false;
            invalidateChannelLocked(i);
            health[i].preempt();
        }
        // Synchronously latch the process-wide preemption gate on the camera thread so
        // preemption cannot be lost across onPause, standby, or Activity recreation.
        gate.latch(gateGeneration);
        notifyAll();
        return true;
    }
    synchronized boolean requestClose(){
        stopped=true;
        closing=true;
        for(int i=0;i<4;i++){
            retryDeferred[i]=false;
            invalidateChannelLocked(i);
        }
        notifyAll();
        return canFinishReleaseLocked();
    }
    synchronized boolean markReleaseLoopDone(){
        releaseLoopDone=true;
        notifyAll();
        return canFinishReleaseLocked();
    }
    synchronized boolean markGlPaused(){
        glPaused=true;
        notifyAll();
        return canFinishReleaseLocked();
    }
    synchronized boolean canFinishRelease(){
        return canFinishReleaseLocked();
    }
    synchronized boolean canForceReleaseOnTimeout(){
        return (stopped||closing)&&!released&&glPaused;
    }
    synchronized boolean tryMarkReleased(){
        if(released)return false;
        released=true;
        notifyAll();
        return true;
    }
    synchronized int inFlightCount(){return inFlightOpens;}
    synchronized boolean isStopped(){return stopped||closing;}
    synchronized boolean isPreempted(){return preempted||gate.isPreempted()||gate.generation()!=gateGeneration;}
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
    private boolean canFinishReleaseLocked(){
        return (stopped||closing)&&!released&&releaseLoopDone&&glPaused&&inFlightOpens==0;
    }
    private boolean isSessionValidLocked(int i,int token){
        return !stopped&&!closing&&!preempted
            &&!gate.isPreempted()&&gate.generation()==gateGeneration
            &&token>0&&health[i].epoch==token;
    }
    private void invalidateChannelLocked(int i){
        sessionEpoch[i]++;
        acceptingEpoch[i]=0;
        activeToken[i]=0;
        sessionFirstFrameNs[i]=live?Long.MIN_VALUE:0L;
        pendingFrameEpoch[i]=0;
        seenTimestamp[i]=0;
    }
    private void settleOpenLocked(int i,int token){
        if(pendingOpenToken[i]==token){
            pendingOpenToken[i]=0;
            opening[i]=false;
        }
        if(inFlightOpens>0)inFlightOpens--;
        notifyAll();
    }
}
