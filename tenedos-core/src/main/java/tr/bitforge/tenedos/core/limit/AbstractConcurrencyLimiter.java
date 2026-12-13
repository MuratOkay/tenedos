package tr.bitforge.tenedos.core.limit;

import tr.bitforge.tenedos.core.Clock;
import tr.bitforge.tenedos.core.metrics.ProxyMetrics;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shared slot accounting and clamping. Subclasses only implement {@link #update(long, long, int, boolean)}.
 */
public abstract class AbstractConcurrencyLimiter implements ConcurrencyLimiter {

    private final String name;
    private final int minLimit;
    private final int maxLimit;
    private final AtomicInteger limit;
    private final AtomicInteger inFlight = new AtomicInteger();
    protected final Clock clock;
    protected final ProxyMetrics metrics;

    protected AbstractConcurrencyLimiter(String name, Clock clock, ProxyMetrics metrics,
                                         int initialLimit, int minLimit, int maxLimit) {
        if (minLimit < 1 || maxLimit < minLimit) {
            throw new IllegalArgumentException("invalid limit bounds [" + minLimit + ", " + maxLimit + "]");
        }
        this.name = name;
        this.clock = clock;
        this.metrics = metrics;
        this.minLimit = minLimit;
        this.maxLimit = maxLimit;
        this.limit = new AtomicInteger(Math.clamp(initialLimit, minLimit, maxLimit));
    }

    @Override
    public final boolean tryAcquire() {
        return tryAcquire(limit.get());
    }

    @Override
    public final boolean tryAcquire(int ceiling) {
        int bound = Math.clamp(ceiling, 1, maxLimit);
        while (true) {
            int current = inFlight.get();
            if (current >= bound) {
                return false;
            }
            if (inFlight.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    @Override
    public final void onSuccess(long rttNanos) {
        int now = inFlight.decrementAndGet();
        update(clock.nanoTime(), rttNanos, now, false);
    }

    @Override
    public final void onFailure() {
        int now = inFlight.decrementAndGet();
        update(clock.nanoTime(), 0, now, true);
    }

    @Override
    public final void onDrop() {
        update(clock.nanoTime(), 0, inFlight.get(), true);
    }

    @Override
    public final void releaseAborted() {
        inFlight.decrementAndGet();
    }

    /** Called exactly once when an acquired request leaves the limiter. */
    protected abstract void update(long nowNanos, long rttNanos, int inFlight, boolean didDrop);

    protected abstract String algorithm();

    protected final void setLimit(int candidate) {
        int clamped = Math.clamp(candidate, minLimit, maxLimit);
        int old = limit.getAndSet(clamped);
        if (old != clamped) {
            metrics.limiterChanged(name, algorithm(), old, clamped, inFlight.get());
        }
    }

    @Override
    public final String name() {
        return name;
    }

    @Override
    public final int limit() {
        return limit.get();
    }

    @Override
    public final int inFlight() {
        return inFlight.get();
    }

    @Override
    public final void forceLimit(int limit) {
        setLimit(limit);
    }

    protected final int currentLimit() {
        return limit.get();
    }

    @Override
    public LimiterSnapshot snapshot() {
        return new LimiterSnapshot(name, algorithm(), limit(), inFlight(), 0, 0, 0);
    }
}
