package cn.l6.avm;

import java.util.*;

// v0.6 used unversioned keys. Only import known, correctly typed values.
final class Preferences {
    static final int VERSION=1;
    static int number(Map<String,?> map,String key,int low,int high,int fallback){
        Object v=map.get(key);
        return v instanceof Integer && (int)v>=low && (int)v<=high?(int)v:fallback;
    }
    static Map<String,Object> clean(Map<String,?> input){
        Map<String,?> raw=input==null?Collections.emptyMap():input;
        Map<String,?> m=raw.containsKey("schema")&&!Integer.valueOf(VERSION).equals(raw.get("schema"))
            ?Collections.emptyMap():raw;
        Map<String,Object> out=new HashMap<>();
        out.put("schema",VERSION);
        out.put("last",number(m,"last",0,3,3));
        out.put("start",number(m,"start",-1,3,-1));
        int f=number(m,"preset",0,140,0);
        out.put("preset",f==105||f==130||f==140?f:0);
        out.put("threshold",number(m,"threshold",10,30,15));
        out.put("mode",number(m,"mode",0,2,Boolean.FALSE.equals(m.get("guides"))?0:m.containsKey("guides")?1:2));
        for(String key:new String[]{"flip","balance","gear","speed","park"}){
            Object v=m.get(key);
            out.put(key,v instanceof Boolean?v:!key.equals("park"));
        }
        CameraTuningProfile base=CameraTuningProfile.defaults();
        for(int i=0;i<4;i++)for(int a=0;a<7;a++){
            String key=i+"/"+a;
            int min=CameraTuningProfile.min(a);
            out.put(key,number(m,key,min,min+CameraTuningProfile.range(a),base.get(a)));
        }
        return out;
    }
    static int pinch(int initial,float span,float distance){
        if(!Float.isFinite(distance)||!Float.isFinite(span)||span<=1||distance<=0)return initial;
        return Math.max(80,Math.min(150,Math.round(initial*span/distance)));
    }
}
