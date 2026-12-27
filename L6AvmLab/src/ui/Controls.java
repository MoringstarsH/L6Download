package cn.l6.avm;

import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;
import static cn.l6.avm.CameraTuningProfile.*;

final class Controls extends FrameLayout {
    static final int BLUE=0xff38bdf8, AMBER=0xfff59e0b, WHITE=0xfff5f8fd, DARK=0xb9141c26;
    static final String[] DIRECTIONS={"左视","右视","前视","后视"};
    static final String[] AXES={"广角视野","畸变修正","上下俯仰","左右偏航","画面旋转","水平平移","垂直平移"};
    static final int[] ORDER={2,3,0,1}, PRESETS={105,130,140};
    static final String[] LENSES={"标准","广角","超广角"};
    final Surround host;
    final State state;
    final TextView[] values=new TextView[7], presets=new TextView[3];
    final SeekBar[] bars=new SeekBar[7];
    SimulationBar simulation;
    RadarView radar;
    TextView wake;
    int settingsY;
    TextView title,badge,lines,mirror,diagnosis;
    final TextView[] missing=new TextView[3];
    DirectionDial dial;
    View panel;
    boolean tuning,advanced;
    String mode="正在连接…",fps="";
    int unit;
    Controls(Surround host){
        super(host);
        this.host=host; state=host.state;
        setOnTouchListener(new TuningGesture(this));
    }
    CameraTuningProfile profile(){return state.profiles[state.id];}
    GradientDrawable box(int color){
        GradientDrawable bg=new GradientDrawable();
        bg.setColor(color);bg.setCornerRadius(unit*.28f);
        return bg;
    }
    TextView label(String text,int color){
        TextView v=new TextView(host);
        v.setText(text);v.setGravity(Gravity.CENTER);v.setTextColor(color);
        v.setTextSize(TypedValue.COMPLEX_UNIT_PX,unit*.33f);
        return v;
    }
    void highlight(TextView v,boolean active){
        v.setTextColor(active?0xff051320:WHITE);
        v.setBackground(box(active?BLUE:DARK));
    }
    TextView button(String text,Runnable action){
        TextView v=label(text,WHITE);highlight(v,false);
        v.setOnClickListener(b->action.run());
        return v;
    }
    void place(View v,int x,int y,int w,int h){
        LayoutParams p=new LayoutParams(w,h);
        p.leftMargin=x;p.topMargin=y;addView(v,p);
    }
    void cell(LinearLayout row,View v,float weight){
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,-1,weight);
        p.setMargins(unit/24,unit/24,unit/24,unit/24);row.addView(v,p);
    }
    LinearLayout row(LinearLayout column,int height){
        LinearLayout l=new LinearLayout(host);
        column.addView(l,new LinearLayout.LayoutParams(-1,height,height==0?1:0));
        return l;
    }
    protected void onSizeChanged(int w,int h,int oldW,int oldH){
        if(w==0||h==0)return;
        removeAllViews();panel=null;tuning=false;
        unit=Math.max(1,Math.min(w/13,h/17));
        int u=unit, edge=Math.round(h*.54f);
        addView(new Vehicle(host));
        addView(radar=new RadarView(host));
        wake=button("已待机   ·   点按恢复",host::manual);
        place(wake,w/2-3*u,h/4,6*u,u);
        wake.setVisibility(host.link.standby?VISIBLE:GONE);
        for(int j=0;j<3;j++){
            TextView alert=missing[j]=label("",AMBER);alert.setBackground(box(DARK));
            alert.setVisibility(GONE);
            place(alert,j==2?w/2-2*u:j==0?w*18/100-2*u:w*82/100-2*u,j==2?h/4:h*73/100,4*u,u);
        }
        dial=new DirectionDial(this);place(dial,u/4,u/4,5*u/2,5*u/2);
        title=label("",WHITE);title.setBackground(box(DARK));
        place(title,w/2-u,u/5,2*u,u*4/5);
        place(button("◎ 调镜头",this::drawer),w-u*4,u/5,u*2,u);
        place(button("⚙ 设置",this::settings),w-u*19/10,u/5,u*17/10,u);
        badge=label("",AMBER);badge.setMaxLines(1);badge.setBackground(box(DARK));
        badge.setTextSize(TypedValue.COMPLEX_UNIT_PX,u*.27f);
        place(badge,w/2-u*5/2,u*11/10,5*u,u*3/5);
        LinearLayout strip=new LinearLayout(host);
        place(strip,u/6,edge,w-u/3,u);
        for(int i=0;i<3;i++){
            final int k=i;
            presets[i]=button(LENSES[i],()->change(FOV,PRESETS[k]));
            cell(strip,presets[i],1);
        }
        lines=button("",()->{state.mode=(state.mode+1)%3;state.prefs.edit().putInt("mode",state.mode).apply();refresh();});
        mirror=button("",()->{state.flip=!state.flip;state.prefs.edit().putBoolean("flip",state.flip).apply();refresh();});
        cell(strip,lines,1.4f);cell(strip,mirror,1.5f);
        for(int i=0;i<2;i++){
            final int id=i;
            View side=new View(host);side.setOnClickListener(v->select(id));
            place(side,i==0?0:w*63/100,edge+u,w*37/100,h-edge-u);
        }
        // Keep the video clear once the driver has finished switching views.
        strip.animate().alpha(.72f).setStartDelay(3800).setDuration(450).start();
        showSimulation();
        status(mode,fps);refresh();
    }
    void showSimulation(){
        if(simulation!=null)removeView(simulation);
        simulation=host.mock==null?null:new SimulationBar(this,host.mock);
        if(simulation!=null)place(simulation,0,getHeight()-unit*2,getWidth(),unit*2);
    }
    void status(String m,String f){
        mode=m;fps=f;
        placeholders();
        if(badge!=null){
            badge.setText(host.mock==null?mode:"模拟信号 · "+mode);
            badge.setTextColor(mode.equals("四路实时")?BLUE:AMBER);
        }
        if(diagnosis!=null)diagnosis.setText(mode+"\n"+fps);
    }
    void placeholders(){
        Engine e=host.current;
        for(int j=0;j<3;j++){
            if(missing[j]==null)continue;
            int i=j==2?state.id:j;
            boolean absent=e!=null&&e.live&&e.rig.health[i].status!=CameraHealth.Status.STREAMING;
            missing[j].setVisibility(absent?VISIBLE:GONE);
            if(absent)missing[j].setText(DIRECTIONS[i]+(e.rig.health[i].exhausted?" · 已暂停":" · 重连中"));
        }
    }
    void select(int id){
        host.manual();direction(id);
    }
    void direction(int id){
        state.id=id;state.prefs.edit().putInt("last",id).apply();
        if(tuning)drawer();
        refresh();
    }
    void change(int a,int tick){update(profile().with(a,tick));}
    void update(CameraTuningProfile p){
        state.save(state.id,p);
        refresh();
    }
    void refresh(){
        state.publish();
        radar.invalidate();wake.setVisibility(host.link.standby?VISIBLE:GONE);
        if(host.current!=null)host.current.view.requestRender();
        placeholders();
        title.setText(DIRECTIONS[state.id]);dial.invalidate();
        lines.setText(new String[]{"参考线 关","仅静态","动态+静态"}[state.mode]);
        lines.setTextColor(state.mode>0?AMBER:WHITE);
        mirror.setText(state.flip?"后视镜像 开":"后视镜像 关");
        for(int i=0;i<3;i++)highlight(presets[i],profile().get(0)==PRESETS[i]);
        for(int a=0;a<7;a++)if(bars[a]!=null){
            bars[a].setProgress(profile().get(a)-min(a));
            values[a].setText(profile().display(a));
        }
    }
    boolean dismissPanel(){
        if(panel==null)return false;
        removeView(panel); panel=null;tuning=false;diagnosis=null;
        java.util.Arrays.fill(bars,null);java.util.Arrays.fill(values,null);
        return true;
    }
    void drawer(){
        dismissPanel();tuning=true;
        LinearLayout col=new LinearLayout(host);col.setOrientation(LinearLayout.VERTICAL);
        col.setBackground(box(0xe010161e));col.setClickable(true);
        int h=Math.round(getHeight()*.38f);
        panel=col;place(col,0,getHeight()-h,getWidth(),h);
        LinearLayout tabs=row(col,0);
        for(int id:ORDER){
            TextView v=button(id<2?(id==0?"左轮侧":"右轮侧"):DIRECTIONS[id],()->select(id));
            highlight(v,id==state.id);cell(tabs,v,1);
        }
        LinearLayout pages=row(col,0);
        for(int i=0;i<2;i++){
            boolean multi=i==1;
            TextView v=button(multi?"多轴位置":"常用",()->{advanced=multi;drawer();});
            highlight(v,multi==advanced);cell(pages,v,1);
        }
        for(int a=advanced?3:0;a<(advanced?7:3);a++)slider(row(col,0),a);
        LinearLayout footer=row(col,0);
        cell(footer,button("还原当前视角默认",()->update(CameraTuningProfile.defaults())),1);
        TextView done=button("完成",this::dismissPanel);highlight(done,true);cell(footer,done,1);
        refresh();
    }
    void slider(LinearLayout row,int a){
        cell(row,label(AXES[a],WHITE),2);
        cell(row,button("−",()->change(a,profile().get(a)-1)),1);
        SeekBar bar=bars[a]=new SeekBar(host);
        bar.setMax(range(a));bar.setThumbTintList(ColorStateList.valueOf(BLUE));
        bar.setProgressTintList(ColorStateList.valueOf(BLUE));
        bar.setContentDescription(AXES[a]);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar b,int p,boolean user){if(user)change(a,p+min(a));}
            public void onStartTrackingTouch(SeekBar b){}
            public void onStopTrackingTouch(SeekBar b){}
        });
        cell(row,bar,6);cell(row,button("+",()->change(a,profile().get(a)+1)),1);
        cell(row,values[a]=label("",BLUE),1.6f);
    }
    void settings(){
        int y=panel!=null&&!tuning?settingsY:0;
        dismissPanel();
        FrameLayout shade=new FrameLayout(host);
        shade.setBackgroundColor(0x70000000);shade.setOnClickListener(v->dismissPanel());
        panel=shade;addView(shade);
        ScrollView scroll=new ScrollView(host);
        scroll.setOnScrollChangeListener((v,x,top,ox,oy)->settingsY=top);
        scroll.post(()->scroll.scrollTo(0,y));
        settingsY=y;
        scroll.setBackgroundColor(0xf211171f);scroll.setClickable(true);
        shade.addView(scroll,new LayoutParams(getWidth()*3/4,-1,Gravity.RIGHT));
        LinearLayout col=new LinearLayout(host);col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(unit/5,unit/4,unit/5,unit/4);scroll.addView(col);
        cell(row(col,unit),button("设置中心     × 关闭",this::dismissPanel),1);
        col.addView(label("画面与默认偏好",BLUE),-1,unit);
        int start=state.prefs.getInt("start",-1),f=state.prefs.getInt("preset",0);
        LinearLayout views=row(col,unit);cell(views,label("启动",WHITE),1);
        for(int id:new int[]{-1,2,3,0,1}){
            TextView v=button(id==-1?"记忆":DIRECTIONS[id],()->{state.prefs.edit().putInt("start",id).apply();settings();});
            highlight(v,start==id);cell(views,v,1);
        }
        LinearLayout lens=row(col,unit);cell(lens,label("视野",WHITE),1);
        for(int i=-1;i<3;i++){
            int value=i<0?0:PRESETS[i];
            TextView v=button(i<0?"记忆":LENSES[i],()->{state.prefs.edit().putInt("preset",value).apply();settings();});
            highlight(v,f==value);cell(lens,v,1);
        }
        toggle(col,"flip","默认后视镜像",true);

        LinearLayout modes=row(col,unit);
        for(int i=0;i<3;i++){
            int value=i;
            TextView b=button(new String[]{"关闭","仅静态","动态+静态"}[i],()->{
                state.mode=value;state.prefs.edit().putInt("mode",value).apply();refresh();settings();
            });
            highlight(b,i==state.mode);cell(modes,b,1);
        }
        toggle(col,"balance","接缝亮度与白平衡",true);
        col.addView(label("辅助线未经实车校准，仅作参考。",AMBER),-1,unit);
        TextView sim=button("模拟车辆信号   "+(host.mock==null?"关":"开"),()->{
            dismissPanel();
            host.mock=host.mock==null?new MockVehicleSignalProvider():null;
            state.mode=state.prefs.getInt("mode",1);
            showSimulation();host.signal();status(mode,fps);
        });
        sim.setTextColor(AMBER);cell(row(col,unit),sim,1);
        col.addView(label("车辆联动   ·   "+(host.mock==null?"无硬件信号":"模拟信号"),BLUE),-1,unit);
        toggle(col,"gear","挡位切换视角",true);
        toggle(col,"speed","超速待机",true);
        int limit=state.prefs.getInt("threshold",15);
        LinearLayout limits=row(col,unit);
        cell(limits,button("−",()->limit(limit-1)),1);
        cell(limits,label("退出阈值   "+limit+" km/h",WHITE),3);
        cell(limits,button("+",()->limit(limit+1)),1);
        toggle(col,"park","P 挡 3 秒后待机",false);
        col.addView(label("镜头参数管理",BLUE),-1,unit);
        for(int id:ORDER){
            CameraTuningProfile p=state.profiles[id];
            String text=DIRECTIONS[id]+"   "+p.display(0)+"   修正 "+p.display(1)+"   俯仰 "+p.display(2)
                +"\n偏航 "+p.display(3)+"   旋转 "+p.display(4)+"   X "+p.display(5)+"   Y "+p.display(6);
            col.addView(label(text,WHITE),-1,unit*6/5);
        }
        cell(row(col,unit),button("还原全部四路镜头默认参数",()->{
            for(int i=0;i<4;i++)state.save(i,CameraTuningProfile.defaults());
            state.prefs.edit().remove("preset").apply();refresh();settings();
        }),1);
        col.addView(label("系统状态与诊断   ·   v0.9.0",BLUE),-1,unit);
        col.addView(diagnosis=label("",WHITE),-1,unit*3/2);status(mode,fps);
        cell(row(col,unit),button("重新连接四路相机",()->{host.asked=false;host.connect();}),1);
        col.addView(label("保留原厂倒车影像兜底，不修改系统。",AMBER),-1,unit);
    }
    void limit(int value){
        state.prefs.edit().putInt("threshold",Math.max(10,Math.min(30,value))).apply();
        host.signal();settings();
    }
    void toggle(LinearLayout col,String key,String text,boolean def){
        boolean value=state.prefs.getBoolean(key,def);
        TextView b=button(text+(value?"   开":"   关"),()->{
            if(key.equals("flip"))state.flip=!value;
            state.prefs.edit().putBoolean(key,!value).apply();host.signal();settings();
        });
        b.setTextColor(value?BLUE:WHITE);cell(row(col,unit),b,1);
    }
}
