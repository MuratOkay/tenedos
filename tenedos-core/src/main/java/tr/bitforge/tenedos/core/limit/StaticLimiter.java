package tr.bitforge.tenedos.core.limit;

import tr.bitforge.tenedos.core.Clock;
import tr.bitforge.tenedos.core.metrics.ProxyMetrics;

/** Fixed-size limiter, used for route budgets and the proxy-wide concurrency guard. */
public final class StaticLimiter extends AbstractConcurrencyLimiter {

    public StaticLimiter(String name, int limit, Clock clock, ProxyMetrics metrics) {
        this(name, limit, limit, clock, metrics);
    }

    /**
     * @param limit      the fixed admission limit
     * @param maxCeiling highest ceiling callers may request via {@link #tryAcquire(int)}
     *                   (high-priority overshoot); must be >= {@code limit}
     */
    public StaticLimiter(String name, int limit, int maxCeiling, Clock clock, ProxyMetrics metrics) {
        super(name, clock, metrics, limit, limit, Math.max(limit, maxCeiling));
    }

    @Override
    protected void update(long nowNanos, long rttNanos, int inFlight, boolean didDrop) {
        // fixed limit: nothing to adapt
    }

    @Override
    protected String algorithm() {
        return "static";
    }
}
