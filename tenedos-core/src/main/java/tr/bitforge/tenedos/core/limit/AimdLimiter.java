package tr.bitforge.tenedos.core.limit;

import tr.bitforge.tenedos.core.Clock;
import tr.bitforge.tenedos.core.metrics.ProxyMetrics;

/**
 * AIMD limiter: additive increase per completed request, multiplicative decrease on errors.
 * Simpler than Gradient2 (no latency baseline) and useful as a control group when comparing
 * behaviours with the same traffic pattern.
 */
public final class AimdLimiter extends AbstractConcurrencyLimiter {

    private final double decreaseFactor;
    private final int minLimit;
    private final int maxLimit;
    private double value;

    public AimdLimiter(String name, Clock clock, ProxyMetrics metrics,
                       int initialLimit, int minLimit, int maxLimit, double decreaseFactor) {
        super(name, clock, metrics, initialLimit, minLimit, maxLimit);
        if (decreaseFactor <= 0 || decreaseFactor >= 1) {
            throw new IllegalArgumentException("decreaseFactor must be in (0,1)");
        }
        this.decreaseFactor = decreaseFactor;
        this.minLimit = minLimit;
        this.maxLimit = maxLimit;
        this.value = Math.clamp(initialLimit, minLimit, maxLimit);
    }

    @Override
    protected synchronized void update(long nowNanos, long rttNanos, int inFlight, boolean didDrop) {
        if (didDrop) {
            value = Math.max(minLimit, value * decreaseFactor);
        } else {
            value = Math.min(maxLimit, value + 1.0 / value);
        }
        setLimit((int) Math.round(value));
    }

    @Override
    protected String algorithm() {
        return "aimd";
    }
}
