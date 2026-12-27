package cn.l6.avm;

final class MockVehicleSignalProvider implements VehicleSignalProvider {
    private static final int[][] SCENES={
        {180,200,200,180,190,190,190,190},
        {140,85,55,120,172,170,170,162},
        {160,160,160,160,112,50,29,76},
        {38,60,31,70,52,28,37,33}
    };
    VehicleState.Gear gear=VehicleState.Gear.P;
    int angle,speed,scene;
    public VehicleState read(long now){
        return new VehicleState(gear,speed,angle,SCENES[scene],VehicleState.Source.MOCK,now);
    }
}
