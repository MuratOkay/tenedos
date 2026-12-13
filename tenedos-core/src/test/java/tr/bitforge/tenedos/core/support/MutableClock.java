package tr.bitforge.tenedos.core.support;

import tr.bitforge.tenedos.core.Clock;

/** Deterministic monotonic clock for tests. */
public final class MutableClock implements Clock {

    private long nanos = 1_000_000_000L;

    @Override
    public long nanoTime() {
        return nanos;
    }

    public MutableClock advanceMillis(long millis) {
        nanos += millis * 1_000_000L;
        return this;
    }

    public MutableClock advanceNanos(long amount) {
        nanos += amount;
        return this;
    }
}
