package tr.bitforge.tenedos.core.limit;

/** Immutable point-in-time view of a limiter, used by the admin API and metrics. */
public record LimiterSnapshot(
        String name,
        String algorithm,
        int limit,
        int inFlight,
        double shortRttMillis,
        double longRttMillis,
        long samples) {

    public LimiterSnapshot withRtt(double shortRttMillis, double longRttMillis, long samples) {
        return new LimiterSnapshot(name, algorithm, limit, inFlight, shortRttMillis, longRttMillis, samples);
    }
}
