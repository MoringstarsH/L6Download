package cn.l6.avm;

// No hardware access. Connect an approved QNX, CarProperty or CAN adapter here
// only after validating wheel sign, gear codes, units and radar ordering.
// Adapter timestamps must be elapsedRealtime, never wall time. Drop incomplete
// snapshots and expire input after 1 s; never replay the last valid gear.
final class HardwareVehicleSignalProviderStub implements VehicleSignalProvider {
    public VehicleState read(long elapsedMs){return VehicleState.unavailable();}
    static VehicleState fresh(VehicleState state,long now){
        return state!=null&&state.timestampMs>=0&&now>=state.timestampMs&&now-state.timestampMs<=1000
            ?state:VehicleState.unavailable();
    }
}
