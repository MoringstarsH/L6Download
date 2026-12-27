package cn.l6.avm;

import java.util.*;

// Process-wide preemption latch & cross-group camera handoff coordinator.
// Survives Engine teardown, onPause, standby, and Activity recreation.
// Preemption is latched synchronously on the camera callback thread and cleared
// ONLY by explicit user manual recovery.
final class PreemptionGate {
    private static final PreemptionGate INSTANCE=new PreemptionGate();
    private boolean preempted;
    private int generation;
    private int closingRigs;
    private Runnable listener;
    private final List<Runnable> onDrained=new ArrayList<>();

    static PreemptionGate global(){return INSTANCE;}
    PreemptionGate(){}

    synchronized boolean isPreempted(){return preempted;}
    synchronized int generation(){return generation;}
    synchronized void setListener(Runnable listener){this.listener=listener;}

    synchronized boolean latch(int expectedGeneration){
        if(expectedGeneration>=0 && expectedGeneration!=generation)return false;
        if(preempted)return false;
        preempted=true;
        generation++;
        Runnable cb=listener;
        if(cb!=null)cb.run();
        return true;
    }

    synchronized int clearForManualRecovery(){
        preempted=false;
        return ++generation;
    }

    synchronized void beginRigClose(){
        closingRigs++;
    }

    void finishRigClose(){
        List<Runnable> pending=null;
        synchronized(this){
            if(closingRigs>0)closingRigs--;
            if(closingRigs==0&&!onDrained.isEmpty()){
                pending=new ArrayList<>(onDrained);
                onDrained.clear();
            }
        }
        if(pending!=null)for(Runnable r:pending)r.run();
    }

    synchronized boolean isHandoffBusy(){
        return closingRigs>0;
    }

    void runWhenClosed(Runnable action){
        boolean runNow;
        synchronized(this){
            runNow=closingRigs==0;
            if(!runNow)onDrained.add(action);
        }
        if(runNow)action.run();
    }

    synchronized void resetForTest(){
        preempted=false;
        generation=0;
        closingRigs=0;
        listener=null;
        onDrained.clear();
    }
}
