package cn.l6.avm;

interface VehicleSignalProvider {
    VehicleState read(long elapsedMs);
}
