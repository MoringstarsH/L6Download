package cn.l6.avm;

import java.util.Locale;

// Immutable snapshots cross the UI / GL thread boundary. Angles use half-degree ticks.
public final class CameraTuningProfile {
    public static final int FOV=0, CORRECTION=1, PITCH=2, YAW=3, ROLL=4, X=5, Y=6;
    private static final int[] MIN={80,0,-50,-40,-30,-15,-15};
    private static final int[] MAX={150,120,50,40,30,15,15};
    private final int[] ticks;

    private CameraTuningProfile(int[] t){ ticks=t; }
    public static CameraTuningProfile defaults(){
        return new CameraTuningProfile(new int[]{130,100,0,0,0,0,0});
    }
    public int get(int axis){ return ticks[axis]; }
    public static int min(int axis){ return MIN[axis]; }
    public static int range(int axis){ return MAX[axis]-MIN[axis]; }
    public CameraTuningProfile with(int axis,int value){
        int[] next=ticks.clone();
        next[axis]=Math.max(MIN[axis],Math.min(MAX[axis],value));
        return new CameraTuningProfile(next);
    }
    public String display(int axis){
        if(axis>=PITCH && axis<=ROLL) return String.format(Locale.ROOT,"%+.1f°",ticks[axis]*.5);
        return ticks[axis]+(axis==FOV?"°":"%");
    }
}
