package tr.bitforge.tenedos.core.outlier;

/** Immutable per-host outlier view for the admin API. */
public record HostHealth(
        String endpointId,
        boolean ejected,
        boolean probing,
        long ejectedUntilNanos,
        int ejectionCount,
        int consecutiveFailures,
        long ejections,
        int probeInFlight) {
}
