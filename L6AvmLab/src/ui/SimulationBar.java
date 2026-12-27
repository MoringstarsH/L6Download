package cn.l6.avm;

import android.widget.*;
import android.content.res.ColorStateList;
import java.util.function.IntConsumer;

final class SimulationBar extends LinearLayout {
    final Controls ui;
    final LinearLayout left,right;
    final MockVehicleSignalProvider source;
    final TextView[] gears=new TextView[4],scenes=new TextView[4];

    SimulationBar(Controls ui,MockVehicleSignalProvider source){
        super(ui.host);this.ui=ui;this.source=source;
        left=new LinearLayout(ui.host);right=new LinearLayout(ui.host);
        for(LinearLayout col:new LinearLayout[]{left,right}){
            col.setOrientation(VERTICAL);col.setBackground(ui.box(0xe20a111b));col.setClickable(true);
        }
        ui.cell(this,left,37);ui.cell(this,new android.view.View(ui.host),26);ui.cell(this,right,37);
        slider("模拟转向  ","°",-540,540,source.angle,v->source.angle=v);
        slider("模拟车速  "," km/h",0,40,source.speed,v->source.speed=v);
        LinearLayout gear=ui.row(right,0),scene=ui.row(right,0);
        String[] names={"安全","前障碍","后近距","全向逼近"};
        for(int i=0;i<4;i++){
            int n=i;
            VehicleState.Gear g=VehicleState.Gear.values()[i];
            gears[i]=ui.panelButton(g.name(),()->{source.gear=g;publish();});
            scenes[i]=ui.panelButton(names[i],()->{source.scene=n;publish();});
            ui.cell(gear,gears[i],1);
            scenes[i].setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,ui.unit*.245f);
            ui.cell(scene,scenes[i],1);
        }
        paint();
    }
    void paint(){
        for(int i=0;i<4;i++){
            ui.highlight(gears[i],source.gear.ordinal()==i,Controls.CARD);
            ui.highlight(scenes[i],source.scene==i,Controls.CARD);
        }
    }
    void publish(){paint();ui.host.signal();}
    void slider(String title,String suffix,int min,int max,int initial,IntConsumer write){
        LinearLayout row=ui.row(left,0);
        TextView label=ui.label(title+initial+suffix,Controls.AMBER);
        label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,ui.unit*.26f);
        label.setText(title.trim()+"\n"+initial+suffix);
        ui.cell(row,label,4);
        SeekBar bar=new SeekBar(ui.host);bar.setMax(max-min);bar.setProgress(initial-min);
        bar.setThumbTintList(ColorStateList.valueOf(Controls.BLUE));
        bar.setProgressTintList(ColorStateList.valueOf(Controls.BLUE));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar b,int p,boolean user){
                if(user){write.accept(p+min);label.setText(title.trim()+"\n"+(p+min)+suffix);ui.host.signal();}
            }
            public void onStartTrackingTouch(SeekBar b){}
            public void onStopTrackingTouch(SeekBar b){}
        });
        ui.cell(row,bar,9);
    }
}
