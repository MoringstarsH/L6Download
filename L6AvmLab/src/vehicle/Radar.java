package cn.l6.avm;

final class Radar {
    static int level(int cm){
        if(cm<=0||cm>500)return -1;
        if(cm<=40)return 3;
        if(cm<=70)return 2;
        if(cm<=120)return 1;
        return 0;
    }
    static int nearest(VehicleState s){
        int near=-1;
        for(int i=0;i<8;i++)if(s.radar(i)>0&&(near<0||s.radar(i)<s.radar(near)))near=i;
        return near;
    }
}
