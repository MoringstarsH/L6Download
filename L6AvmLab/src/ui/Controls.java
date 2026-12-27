package cn.l6.avm;

import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;
import static cn.l6.avm.CameraTuningProfile.*;

final class Controls extends FrameLayout {
    static final String VERSION="v1.0.0-RC";
    static final int BLUE=0xff38bdf8, BLUE_SOFT=0xff7dd3fc, AMBER=0xfff59e0b, GOLD=0xffffcc4d;
    static final int WHITE=0xfff5f8fd, MUTED=0xff9fb0c4, DARK=0xd4101822;
    static final int CARD=0xff1b2634, SUBCARD=0xff141d28, CTRL=0xff253447, BORDER=0x40a8c8e8;
    static final String[] DIRECTIONS={"左视","右视","前视","后视"};
    static final String[] AXES={"广角视野","畸变修正","上下俯仰","左右偏航","画面旋转","水平平移","垂直平移"};
    static final int[] ORDER={2,3,0,1}, PRESETS={105,130,140};
    static final String[] LENSES={"标准","广角","超广角"};
    static final String[] GUIDE_LABELS={"参考线 关","仅静态","动态+静态"};
    final Surround host;
    final State state;
    final TextView[] values=new TextView[7], presets=new TextView[3];
    final SeekBar[] bars=new SeekBar[7];
    SimulationBar simulation;
    RadarView radar;
    LinearLayout strip;
    TextView wake;
    int settingsY;
    TextView title,badge,lines,mirror,diagnosis;
    final TextView[] missing=new TextView[3];
    DirectionDial dial;
    TuningGesture gesture;
    View panel;
    boolean tuning,advanced;
    String mode="正在连接…",fps="";
    int unit;
    Controls(Surround host){
        super(host);
        this.host=host; state=host.state;
        setOnTouchListener(gesture=new TuningGesture(this));
    }
    void cancelActiveGesture(){
        if(gesture!=null)gesture.cancelActiveGesture();
    }
    CameraTuningProfile profile(){return state.profiles[state.id];}
    GradientDrawable box(int color){return box(color,BORDER);}
    GradientDrawable box(int color,int stroke){
        GradientDrawable bg=new GradientDrawable();
        bg.setColor(color);bg.setCornerRadius(unit*.26f);
        if(stroke!=0)bg.setStroke(Math.max(1,Math.round(unit*.018f)),stroke);
        return bg;
    }
    TextView label(String text,int color){
        TextView v=new TextView(host);
        v.setText(text);v.setGravity(Gravity.CENTER);v.setTextColor(color);
        v.setTextSize(TypedValue.COMPLEX_UNIT_PX,unit*.32f);
        return v;
    }
    void highlight(TextView v,boolean active){highlight(v,active,DARK);}
    void highlight(TextView v,boolean active,int inactiveBg){
        v.setTextColor(active?0xff04121e:WHITE);
        v.setTypeface(null,active?Typeface.BOLD:Typeface.NORMAL);
        v.setBackground(box(active?BLUE:inactiveBg,active?0:BORDER));
    }
    TextView button(String text,Runnable action){
        TextView v=label(text,WHITE);highlight(v,false);
        v.setOnClickListener(b->{wakeStrip();action.run();});
        return v;
    }
    TextView panelButton(String text,Runnable action){
        TextView v=label(text,WHITE);highlight(v,false,CARD);
        v.setOnClickListener(b->action.run());
        return v;
    }
    void place(View v,int x,int y,int w,int h){
        LayoutParams p=new LayoutParams(w,h);
        p.leftMargin=x;p.topMargin=y;addView(v,p);
    }
    void cell(LinearLayout row,View v,float weight){
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,-1,weight);
        int m=Math.max(2,unit/24);
        p.setMargins(m,m,m,m);row.addView(v,p);
    }
    LinearLayout row(LinearLayout column,int height){
        LinearLayout l=new LinearLayout(host);
        column.addView(l,new LinearLayout.LayoutParams(-1,height,height==0?1:0));
        return l;
    }
    void wakeStrip(){
        if(strip==null)return;
        strip.animate().cancel();
        strip.setAlpha(1f);
        if(!tuning)strip.animate().alpha(.86f).setStartDelay(4000).setDuration(450).start();
    }
    protected void onSizeChanged(int w,int h,int oldW,int oldH){
        if(w==0||h==0)return;
        dismissPanel();
        removeAllViews();
        unit=Math.max(1,Math.min(w/13,h/17));
        int u=unit, edge=Math.round(h*.54f);
        addView(new Vehicle(host));
        addView(radar=new RadarView(host));
        wake=button("已待机   ·   点按恢复",()->{
            if(host.isPreempted())host.recoverFromPreemption();
            else host.manual();
        });
        wake.setTextSize(TypedValue.COMPLEX_UNIT_PX,u*.29f);
        wake.setBackground(box(0xe6111924,0x6638bdf8));
        place(wake,w/2-3*u,h/4,6*u,u);
        wake.setVisibility(host.link.standby||host.isPreempted()?VISIBLE:GONE);
        for(int j=0;j<3;j++){
            TextView alert=missing[j]=label("",AMBER);alert.setBackground(box(DARK));
            alert.setVisibility(GONE);
            place(alert,j==2?w/2-2*u:j==0?w*18/100-2*u:w*82/100-2*u,j==2?h/4:h*73/100,4*u,u);
        }
        dial=new DirectionDial(this);place(dial,u/4,u/4,5*u/2,5*u/2);
        title=label("",WHITE);title.setTypeface(null,Typeface.BOLD);title.setBackground(box(DARK));
        place(title,w/2-u,u/5,2*u,u*4/5);
        place(button("◎ 调镜头",this::drawer),w-u*4,u/5,u*2,u);
        place(button("⚙ 设置",this::settings),w-u*19/10,u/5,u*17/10,u);
        badge=label("",AMBER);badge.setMaxLines(1);badge.setBackground(box(DARK));
        badge.setTextSize(TypedValue.COMPLEX_UNIT_PX,u*.27f);
        place(badge,w/2-u*5/2,u*11/10,5*u,u*3/5);
        strip=new LinearLayout(host);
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
        // Keep video clear while preserving crisp button legibility.
        wakeStrip();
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
            boolean absent=!host.isPreempted()&&e!=null&&e.live
                &&e.rig.health[i].status!=CameraHealth.Status.STREAMING
                &&e.rig.health[i].status!=CameraHealth.Status.PREEMPTED;
            missing[j].setVisibility(absent?VISIBLE:GONE);
            if(absent)missing[j].setText(DIRECTIONS[i]+(e.rig.health[i].exhausted?" · 已暂停":" · 重连中"));
        }
    }
    void select(int id){
        host.manual();direction(id);
    }
    void direction(int id){
        if(state.id!=id)cancelActiveGesture();
        state.id=id;state.prefs.edit().putInt("last",id).apply();
        if(tuning)drawer();
        refresh();
    }
    void change(int a,int tick){update(profile().with(a,tick));}
    void update(CameraTuningProfile p){
        state.save(state.id,p);
        refresh();
    }
    void updateFor(int cameraId,CameraTuningProfile p){
        if(!tuning||cameraId!=state.id)return;
        state.save(cameraId,p);
        refresh();
    }
    void refresh(){
        state.publish();
        if(radar!=null)radar.invalidate();
        if(wake!=null){
            boolean preempted=host.isPreempted();
            boolean show=preempted||host.link.standby;
            wake.setVisibility(show?VISIBLE:GONE);
            LayoutParams wp=(LayoutParams)wake.getLayoutParams();
            if(preempted){
                wake.setText("相机被系统或原厂占用，已自动让出 · 点此手动恢复");
                wake.setTextColor(GOLD);
                wake.setBackground(box(0xee1c1512,0x88f59e0b));
                if(wp!=null&&getWidth()>0){wp.width=getWidth()-unit;wp.leftMargin=unit/2;wake.setLayoutParams(wp);}
            }else if(host.link.standby){
                wake.setText("已待机   ·   点按恢复");
                wake.setTextColor(WHITE);
                wake.setBackground(box(0xe6111924,0x6638bdf8));
                if(wp!=null&&getWidth()>0){wp.width=6*unit;wp.leftMargin=getWidth()/2-3*unit;wake.setLayoutParams(wp);}
            }
        }
        if(host.current!=null)host.current.view.requestRender();
        placeholders();
        if(title==null)return;
        title.setText(DIRECTIONS[state.id]);dial.invalidate();
        lines.setText(GUIDE_LABELS[state.mode]);
        lines.setTextColor(state.mode>0?GOLD:WHITE);
        lines.setTypeface(null,state.mode>0?Typeface.BOLD:Typeface.NORMAL);
        mirror.setText(state.flip?"后视镜像 开":"后视镜像 关");
        for(int i=0;i<3;i++)highlight(presets[i],profile().get(0)==PRESETS[i]);
        for(int a=0;a<7;a++)if(bars[a]!=null){
            bars[a].setProgress(profile().get(a)-min(a));
            values[a].setText(profile().display(a));
        }
    }
    boolean dismissPanel(){
        if(panel==null)return false;
        cancelActiveGesture();
        removeView(panel); panel=null;tuning=false;diagnosis=null;
        java.util.Arrays.fill(bars,null);java.util.Arrays.fill(values,null);
        wakeStrip();
        return true;
    }
    void drawer(){
        dismissPanel();cancelActiveGesture();tuning=true;
        wakeStrip();
        LinearLayout col=new LinearLayout(host);col.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg=new GradientDrawable();
        bg.setColor(0xea0e151e);
        float r=unit*.34f;
        bg.setCornerRadii(new float[]{r,r,r,r,0,0,0,0});
        bg.setStroke(Math.max(1,Math.round(unit*.02f)),BORDER);
        col.setBackground(bg);col.setClickable(true);
        int pad=Math.max(4,unit/8);
        col.setPadding(pad,pad,pad,pad);
        int h=Math.round(getHeight()*.39f);
        panel=col;place(col,0,getHeight()-h,getWidth(),h);
        LinearLayout tabs=row(col,0);
        for(int id:ORDER){
            TextView v=panelButton(id<2?(id==0?"左轮侧":"右轮侧"):DIRECTIONS[id],()->select(id));
            highlight(v,id==state.id,CARD);cell(tabs,v,1);
        }
        LinearLayout pages=row(col,0);
        for(int i=0;i<2;i++){
            boolean multi=i==1;
            TextView v=panelButton(multi?"多轴位置":"常用",()->{advanced=multi;drawer();});
            highlight(v,multi==advanced,CARD);cell(pages,v,1);
        }
        for(int a=advanced?3:0;a<(advanced?7:3);a++)slider(row(col,0),a);
        LinearLayout footer=row(col,0);
        cell(footer,panelButton("还原当前视角默认",()->update(CameraTuningProfile.defaults())),1);
        TextView done=panelButton("完成",this::dismissPanel);highlight(done,true,CARD);cell(footer,done,1);
        refresh();
    }
    void slider(LinearLayout row,int a){
        TextView name=label(AXES[a],WHITE);
        name.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        name.setPadding(unit/8,0,0,0);
        cell(row,name,2.1f);
        cell(row,panelButton("−",()->change(a,profile().get(a)-1)),.95f);
        SeekBar bar=bars[a]=new SeekBar(host);
        bar.setMax(range(a));bar.setThumbTintList(ColorStateList.valueOf(BLUE));
        bar.setProgressTintList(ColorStateList.valueOf(BLUE));
        bar.setContentDescription(AXES[a]);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar b,int p,boolean user){if(user)change(a,p+min(a));}
            public void onStartTrackingTouch(SeekBar b){}
            public void onStopTrackingTouch(SeekBar b){}
        });
        cell(row,bar,5.8f);cell(row,panelButton("+",()->change(a,profile().get(a)+1)),.95f);
        TextView val=values[a]=label("",BLUE_SOFT);
        val.setTypeface(null,Typeface.BOLD);
        cell(row,val,1.65f);
    }
    void section(LinearLayout col,String text){
        TextView v=label(text,BLUE_SOFT);
        v.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        v.setTypeface(null,Typeface.BOLD);
        v.setTextSize(TypedValue.COMPLEX_UNIT_PX,unit*.29f);
        v.setPadding(unit/8,unit/5,0,unit/14);
        col.addView(v,new LinearLayout.LayoutParams(-1,-2));
    }
    void notice(LinearLayout col,String text){
        TextView v=label(text,0xfffbbf24);
        v.setTextSize(TypedValue.COMPLEX_UNIT_PX,unit*.265f);
        v.setBackground(box(0x20f59e0b,0x55f59e0b));
        v.setPadding(unit/6,unit/10,unit/6,unit/10);
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);
        int m=Math.max(2,unit/20);
        p.setMargins(m,m*2,m,m*2);
        col.addView(v,p);
    }
    void toggleCard(LinearLayout col,String text,boolean on,int accent,Runnable action){
        LinearLayout card=new LinearLayout(host);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(box(CARD,on?accent&0x77ffffff:BORDER));
        card.setPadding(unit/4,unit/12,unit/6,unit/12);
        card.setOnClickListener(v->action.run());
        TextView name=label(text,WHITE);
        name.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        name.setTextSize(TypedValue.COMPLEX_UNIT_PX,unit*.31f);
        card.addView(name,new LinearLayout.LayoutParams(0,-1,1));
        TextView pill=label(on?"开":"关",on?0xff04121e:MUTED);
        pill.setTypeface(null,Typeface.BOLD);
        pill.setTextSize(TypedValue.COMPLEX_UNIT_PX,unit*.28f);
        pill.setBackground(box(on?accent:CTRL,0));
        card.addView(pill,new LinearLayout.LayoutParams(unit*11/10,unit*11/20));
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,unit*92/100);
        int m=Math.max(2,unit/24);
        p.setMargins(m,m,m,m);
        col.addView(card,p);
    }
    void settings(){
        int y=panel!=null&&!tuning?settingsY:0;
        dismissPanel();
        FrameLayout shade=new FrameLayout(host);
        shade.setBackgroundColor(0x78000000);shade.setOnClickListener(v->dismissPanel());
        panel=shade;addView(shade);
        ScrollView scroll=new ScrollView(host);
        scroll.setOnScrollChangeListener((v,x,top,ox,oy)->settingsY=top);
        scroll.post(()->scroll.scrollTo(0,y));
        settingsY=y;
        scroll.setBackgroundColor(0xf60e141c);scroll.setClickable(true);
        shade.addView(scroll,new LayoutParams(getWidth()*3/4,-1,Gravity.RIGHT));
        LinearLayout col=new LinearLayout(host);col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(unit/4,unit/4,unit/4,unit/2);scroll.addView(col);

        LinearLayout header=row(col,unit);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView hTitle=label("设置中心   "+VERSION,WHITE);
        hTitle.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        hTitle.setTypeface(null,Typeface.BOLD);
        hTitle.setTextSize(TypedValue.COMPLEX_UNIT_PX,unit*.36f);
        hTitle.setPadding(unit/10,0,0,0);
        cell(header,hTitle,2.6f);
        cell(header,panelButton("✕ 关闭",this::dismissPanel),1.1f);

        section(col,"画面与默认偏好");
        int start=state.prefs.getInt("start",-1),f=state.prefs.getInt("preset",0);
        LinearLayout views=row(col,unit*92/100);
        TextView startLbl=label("启动",MUTED);startLbl.setTextSize(TypedValue.COMPLEX_UNIT_PX,unit*.29f);
        cell(views,startLbl,.85f);
        for(int id:new int[]{-1,2,3,0,1}){
            TextView v=panelButton(id==-1?"记忆":DIRECTIONS[id],()->{state.prefs.edit().putInt("start",id).apply();settings();});
            v.setTextSize(TypedValue.COMPLEX_UNIT_PX,unit*.29f);
            highlight(v,start==id,CARD);cell(views,v,1);
        }
        LinearLayout lens=row(col,unit*92/100);
        TextView lensLbl=label("视野",MUTED);lensLbl.setTextSize(TypedValue.COMPLEX_UNIT_PX,unit*.29f);
        cell(lens,lensLbl,.85f);
        for(int i=-1;i<3;i++){
            int value=i<0?0:PRESETS[i];
            TextView v=panelButton(i<0?"记忆":LENSES[i],()->{state.prefs.edit().putInt("preset",value).apply();settings();});
            v.setTextSize(TypedValue.COMPLEX_UNIT_PX,unit*.29f);
            highlight(v,f==value,CARD);cell(lens,v,1);
        }
        LinearLayout modes=row(col,unit*92/100);
        TextView modeLbl=label("轨线",MUTED);modeLbl.setTextSize(TypedValue.COMPLEX_UNIT_PX,unit*.29f);
        cell(modes,modeLbl,.85f);
        for(int i=0;i<3;i++){
            int value=i;
            TextView b=panelButton(new String[]{"关闭","仅静态","动态+静态"}[i],()->{
                state.mode=value;state.prefs.edit().putInt("mode",value).apply();refresh();settings();
            });
            b.setTextSize(TypedValue.COMPLEX_UNIT_PX,unit*.29f);
            highlight(b,i==state.mode,CARD);cell(modes,b,1.2f);
        }
        toggle(col,"flip","默认后视镜像",true);
        toggle(col,"balance","接缝亮度与白平衡",true);
        notice(col,"辅助线未经实车校准，仅作参考。");

        section(col,"车辆联动   ·   "+(host.mock==null?"无硬件信号":"模拟信号"));
        toggleCard(col,"模拟车辆信号（离线调试）",host.mock!=null,AMBER,()->{
            dismissPanel();
            host.mock=host.mock==null?new MockVehicleSignalProvider():null;
            showSimulation();host.signal();status(mode,fps);
        });
        toggle(col,"gear","挡位切换视角",true);
        toggle(col,"speed","超速待机",true);
        int limit=state.prefs.getInt("threshold",15);
        LinearLayout limits=new LinearLayout(host);
        limits.setGravity(Gravity.CENTER_VERTICAL);
        limits.setBackground(box(CARD,BORDER));
        limits.setPadding(unit/4,unit/14,unit/8,unit/14);
        TextView limitTitle=label("退出阈值",WHITE);
        limitTitle.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        limitTitle.setTextSize(TypedValue.COMPLEX_UNIT_PX,unit*.31f);
        limits.addView(limitTitle,new LinearLayout.LayoutParams(0,-1,2.2f));
        TextView minus=panelButton("−",()->limit(limit-1));minus.setBackground(box(CTRL,BORDER));
        cell(limits,minus,.9f);
        TextView limitVal=label(limit+" km/h",BLUE_SOFT);limitVal.setTypeface(null,Typeface.BOLD);
        cell(limits,limitVal,1.6f);
        TextView plus=panelButton("+",()->limit(limit+1));plus.setBackground(box(CTRL,BORDER));
        cell(limits,plus,.9f);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,unit*92/100);
        int m=Math.max(2,unit/24);lp.setMargins(m,m,m,m);
        col.addView(limits,lp);
        toggle(col,"park","P 挡 3 秒后待机",false);

        section(col,"镜头参数管理");
        LinearLayout summary=new LinearLayout(host);
        summary.setOrientation(LinearLayout.VERTICAL);
        summary.setBackground(box(SUBCARD,0x30a8c8e8));
        summary.setPadding(unit/5,unit/8,unit/5,unit/8);
        for(int id:ORDER){
            CameraTuningProfile p=state.profiles[id];
            String text=DIRECTIONS[id]+"   视野 "+p.display(0)+" · 修正 "+p.display(1)+" · 俯仰 "+p.display(2)
                +"\n偏航 "+p.display(3)+" · 旋转 "+p.display(4)+" · X "+p.display(5)+" · Y "+p.display(6);
            TextView rowText=label(text,WHITE);
            rowText.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
            rowText.setTextSize(TypedValue.COMPLEX_UNIT_PX,unit*.255f);
            rowText.setPadding(0,unit/14,0,unit/14);
            summary.addView(rowText,new LinearLayout.LayoutParams(-1,-2));
        }
        LinearLayout.LayoutParams sp=new LinearLayout.LayoutParams(-1,-2);
        sp.setMargins(m,m,m,m*2);col.addView(summary,sp);
        cell(row(col,unit*92/100),panelButton("还原全部四路镜头默认参数",()->{
            for(int i=0;i<4;i++)state.save(i,CameraTuningProfile.defaults());
            state.prefs.edit().remove("preset").apply();refresh();settings();
        }),1);

        section(col,"系统状态与诊断   ·   "+VERSION);
        diagnosis=label("",WHITE);
        diagnosis.setTextSize(TypedValue.COMPLEX_UNIT_PX,unit*.28f);
        diagnosis.setBackground(box(SUBCARD,0x30a8c8e8));
        diagnosis.setPadding(unit/5,unit/8,unit/5,unit/8);
        LinearLayout.LayoutParams dp=new LinearLayout.LayoutParams(-1,-2);
        dp.setMargins(m,m,m,m*2);col.addView(diagnosis,dp);
        status(mode,fps);
        cell(row(col,unit*92/100),panelButton("重新连接四路相机",()->{dismissPanel();host.reconnect();}),1);
        notice(col,"保留原厂倒车影像兜底，不修改系统。");
    }
    void limit(int value){
        state.prefs.edit().putInt("threshold",Math.max(10,Math.min(30,value))).apply();
        host.signal();settings();
    }
    void toggle(LinearLayout col,String key,String text,boolean def){
        boolean value=state.prefs.getBoolean(key,def);
        toggleCard(col,text,value,BLUE,()->{
            if(key.equals("flip"))state.flip=!value;
            state.prefs.edit().putBoolean(key,!value).apply();host.signal();settings();
        });
    }
}
