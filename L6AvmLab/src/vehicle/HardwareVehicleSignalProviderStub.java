package cn.l6.avm;

/**
 * Hardware vehicle signal adapter stub (safe no-op until real-car verification).
 *
 * <p>Integration contract for real L6 vehicle reconnection (replace {@code Surround.hardware}):
 * <ul>
 *   <li><b>Gear ({@link VehicleState.Gear})</b>: map vehicle PRND to {@code P/R/N/D}; return
 *       {@code UNKNOWN} when bus is offline. Never replay the last valid gear across timeouts.</li>
 *   <li><b>Speed ({@code speedKmh})</b>: non-negative finite km/h in {@code [0, 300]}.</li>
 *   <li><b>Steering ({@code steeringAngleDeg})</b>: steering wheel angle in degrees, clamped to
 *       {@code [-540, +540]} (positive = right turn, negative = left turn; verify sign and
 *       steering ratio on the real vehicle before enabling dynamic tracks).</li>
 *   <li><b>8-zone radar ({@code radarCm[8]})</b>: centimetres in {@code [1, 500]}, {@code -1} if
 *       absent/clear. Index order: {@code 0..3} = front left -> front right, {@code 4..7} = rear
 *       left -> rear right.</li>
 *   <li><b>Timestamp ({@code timestampMs})</b>: strictly {@code SystemClock.elapsedRealtime()}
 *       (monotonic, never wall-clock time). Snapshots older than {@value #MAX_AGE_MS} ms or in the
 *       future are rejected by {@link #fresh(VehicleState, long)} as {@code UNAVAILABLE}.</li>
 *   <li><b>Source</b>: set {@link VehicleState.Source#HARDWARE} only after validating bus
 *       permissions, units, sign conventions, radar order, and OEM camera concurrency policy.</li>
 * </ul>
 */
final class HardwareVehicleSignalProviderStub implements VehicleSignalProvider {
    static final long MAX_AGE_MS=1000;

    @Override
    public VehicleState read(long elapsedMs){return VehicleState.unavailable();}

    /** Rejects null, future, or stale ({@code > 1000 ms}) vehicle signal snapshots. */
    static VehicleState fresh(VehicleState state,long now){
        return state!=null&&state.timestampMs>=0&&now>=state.timestampMs&&now-state.timestampMs<=MAX_AGE_MS
            ?state:VehicleState.unavailable();
    }
}
