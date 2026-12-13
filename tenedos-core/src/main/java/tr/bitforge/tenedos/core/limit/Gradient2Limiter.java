package tr.bitforge.tenedos.core.limit;

import tr.bitforge.tenedos.core.Clock;
import tr.bitforge.tenedos.core.metrics.ProxyMetrics;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Netflix-style Gradient2 adaptive concurrency limiter.
 *
 * <p>Every completed request feeds an RTT sample into two windows. The <em>long</em> window's
 * minimum is treated as the no-load RTT {@code rttNoLoad}; the <em>short</em> window's minimum
 * approximates the RTT our current queueing is causing.</p>
 *
 * <pre>
 *   gradient = clamp(rttNoLoad / shortRtt, minGradient, 1)
 *   limit'   = limit * gradient + queueSize      (additive increase of the queue we tolerate)
 *   on drop  : limit' = limit * backoffRatio     (multiplicative decrease)
 *   on RTT inflation (shortRtt &gt; rttNoLoad * congestionRatio):
 *              limit' = limit * congestionBackoff
 * </pre>
 *
 * <p>Because the limit is derived from observed latency rather than CPU or queue depth, it adapts
 * to a backend that is <em>slow rather than dead</em> — the exact failure mode that makes naive
 * round-robin proxies cascade.</p>
 */
public final class Gradient2Limiter extends AbstractConcurrencyLimiter {

    private final Gradient2Config config;
    private final SlidingTimeWindow shortWindow;
    private final SlidingTimeWindow longWindow;
    private final AtomicLong samples = new AtomicLong();
    private final double initialLimit;

    /** Latency baseline with no queueing. Guarded by {@code this}. */
    private long rttNoLoadNanos;
    /** Fractional limit accumulator. Guarded by {@code this}. */
    private double limitValue;
    private volatile long lastShortRttNanos;
    private volatile long lastLongRttNanos;

    public Gradient2Limiter(String name, Clock clock, ProxyMetrics metrics, Gradient2Config config) {
        super(name, clock, metrics, config.initialLimit(), config.minLimit(), config.maxLimit());
        this.config = config;
        this.initialLimit = config.initialLimit();
        this.limitValue = config.initialLimit();
        this.shortWindow = new SlidingTimeWindow(
                config.shortWindow().capacity(),
                millisToNanos(config.shortWindow().millis()));
        this.longWindow = new SlidingTimeWindow(
                config.longWindow().capacity(),
                millisToNanos(config.longWindow().millis()));
    }

    @Override
    protected synchronized void update(long nowNanos, long rttNanos, int inFlight, boolean didDrop) {
        samples.incrementAndGet();
        if (rttNanos > 0) {
            shortWindow.add(nowNanos, rttNanos);
            longWindow.add(nowNanos, rttNanos);
        }
        long shortMin = shortWindow.min();
        long longMin = longWindow.min();
        lastShortRttNanos = shortMin;
        lastLongRttNanos = longMin;

        if (shortMin <= 0) {
            if (didDrop) {
                applyBackoff();
            }
            return;
        }

        if (longMin <= 0) {
            // The long window expired (idle period): re-baseline instead of comparing against
            // a stale low-water mark, otherwise the first post-idle response would over-shrink.
            rttNoLoadNanos = shortMin;
        } else if (rttNoLoadNanos == 0 || shortMin < rttNoLoadNanos) {
            rttNoLoadNanos = Math.min(longMin, shortMin);
        }

        double current = limitValue;
        double next;
        if (didDrop) {
            next = current * config.backoffRatio();
        } else if (shortMin > rttNoLoadNanos * config.congestionRatio()) {
            next = current * config.congestionBackoff();
        } else {
            double gradient = Math.max(config.minGradient(), Math.min(1.0, (double) rttNoLoadNanos / shortMin));
            next = current * gradient + config.queueSize();
        }
        apply(next);
    }

    private void applyBackoff() {
        apply(currentLimit() * config.backoffRatio());
    }

    private void apply(double candidate) {
        double clamped = Math.clamp(candidate, config.minLimit(), config.maxLimit());
        limitValue = clamped;
        setLimit((int) Math.round(clamped));
    }

    @Override
    protected String algorithm() {
        return "gradient2";
    }

    @Override
    public LimiterSnapshot snapshot() {
        return new LimiterSnapshot(name(), algorithm(), limit(), inFlight(),
                nanosToMillis(lastShortRttNanos), nanosToMillis(lastLongRttNanos), samples.get());
    }

    public double initialLimit() {
        return initialLimit;
    }

    public long noLoadRttNanos() {
        return rttNoLoadNanos;
    }

    private static long millisToNanos(long millis) {
        return millis * 1_000_000L;
    }

    private static double nanosToMillis(long nanos) {
        return Math.round(nanos / 10_000.0) / 100.0;
    }
}
