package cn.l6.avm;

/**
 * Abstraction for vehicle telemetry (gear, speed, steering angle, 8-zone radar).
 * Implementations must be non-blocking on the UI thread and stamp snapshots with
 * monotonic {@code SystemClock.elapsedRealtime()} milliseconds.
 *
 * <p>Hardware implementations can override {@link #subscribe(Runnable)} and
 * {@link #unsubscribe()} to push live bus updates directly to the foreground UI
 * without polling.
 */
interface VehicleSignalProvider {
    VehicleState read(long elapsedMs);
    default void subscribe(Runnable onUpdate){}
    default void unsubscribe(){}
}
