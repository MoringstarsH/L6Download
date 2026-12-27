package cn.l6.avm;

/**
 * Abstraction for vehicle telemetry (gear, speed, steering angle, 8-zone radar).
 * Implementations must be non-blocking on the UI thread and stamp snapshots with
 * monotonic {@code SystemClock.elapsedRealtime()} milliseconds.
 */
interface VehicleSignalProvider {
    VehicleState read(long elapsedMs);
}
