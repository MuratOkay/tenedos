package tr.bitforge.tenedos.core.breaker;

/** Immutable circuit breaker view for the admin API. */
public record CircuitSnapshot(
        String name,
        CircuitState state,
        double failureRate,
        int requestsInWindow,
        long trips,
        long openRemainingMillis) {
}
