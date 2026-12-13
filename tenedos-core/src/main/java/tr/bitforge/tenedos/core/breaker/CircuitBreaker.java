package tr.bitforge.tenedos.core.breaker;

import tr.bitforge.tenedos.core.Clock;
import tr.bitforge.tenedos.core.metrics.ProxyMetrics;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Count-based circuit breaker ({@code CLOSED -> OPEN -> HALF_OPEN -> CLOSED}).
 *
 * <p>Unlike a naive implementation, every acquisition returns a {@link Permit}. The permit knows
 * whether it was issued by the half-open state, so completions of requests admitted <em>before</em>
 * a trip can never corrupt half-open accounting.</p>
 */
public final class CircuitBreaker {

    /**
     * Immutable configuration. A plain class (not a record) on purpose: the NetBeans-based Java
     * language server crashes on this file's record compact constructor, and a class keeps the
     * accessor-style API used by the rest of the code.
     */
    public static final class Config {

        private final String name;
        private final int windowSize;
        private final int minimumRequests;
        private final double failureRateThreshold;
        private final long openNanos;
        private final int halfOpenPermits;
        private final int halfOpenSuccessesToClose;

        public Config(String name, int windowSize, int minimumRequests, double failureRateThreshold,
                      long openNanos, int halfOpenPermits, int halfOpenSuccessesToClose) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("name required");
            }
            if (windowSize < 2 || minimumRequests < 1 || minimumRequests > windowSize) {
                throw new IllegalArgumentException("invalid window/minimumRequests");
            }
            if (failureRateThreshold <= 0 || failureRateThreshold > 1) {
                throw new IllegalArgumentException("failureRateThreshold must be in (0,1]");
            }
            if (openNanos <= 0 || halfOpenPermits < 1 || halfOpenSuccessesToClose < 1) {
                throw new IllegalArgumentException("invalid open/half-open settings");
            }
            this.name = name;
            this.windowSize = windowSize;
            this.minimumRequests = minimumRequests;
            this.failureRateThreshold = failureRateThreshold;
            this.openNanos = openNanos;
            this.halfOpenPermits = halfOpenPermits;
            this.halfOpenSuccessesToClose = halfOpenSuccessesToClose;
        }

        public static Config defaults(String name) {
            return new Config(name, 50, 20, 0.5, 5_000_000_000L, 3, 3);
        }

        public String name() {
            return name;
        }

        public int windowSize() {
            return windowSize;
        }

        public int minimumRequests() {
            return minimumRequests;
        }

        public double failureRateThreshold() {
            return failureRateThreshold;
        }

        public long openNanos() {
            return openNanos;
        }

        public int halfOpenPermits() {
            return halfOpenPermits;
        }

        public int halfOpenSuccessesToClose() {
            return halfOpenSuccessesToClose;
        }
    }

    /** A granted request slot; must be completed exactly once. */
    public interface Permit {

        void complete(boolean failure);

        void abort();
    }

    private final Config config;
    private final Clock clock;
    private final ProxyMetrics metrics;
    private final boolean[] outcomes;

    private int head;
    private int size;
    private int failures;

    private CircuitState state = CircuitState.CLOSED;
    private long openedAtNanos;
    private long trips;
    private int halfOpenInFlight;
    private int halfOpenSuccesses;

    public CircuitBreaker(Config config, Clock clock, ProxyMetrics metrics) {
        this.config = config;
        this.clock = clock;
        this.metrics = metrics;
        this.outcomes = new boolean[config.windowSize()];
    }

    /** @return a permit, or {@code null} when the call must be rejected. */
    public synchronized Permit tryAcquire() {
        long now = clock.nanoTime();
        if (state == CircuitState.OPEN && now - openedAtNanos >= config.openNanos()) {
            transition(CircuitState.HALF_OPEN);
        }
        if (state == CircuitState.OPEN) {
            return null;
        }
        boolean halfOpen = state == CircuitState.HALF_OPEN;
        if (halfOpen) {
            if (halfOpenInFlight >= config.halfOpenPermits()) {
                return null;
            }
            halfOpenInFlight++;
        }
        return new Grant(halfOpen);
    }

    private synchronized void onResult(boolean halfOpen, boolean failure) {
        if (halfOpen) {
            halfOpenInFlight = Math.max(0, halfOpenInFlight - 1);
            if (failure) {
                open();
            } else {
                halfOpenSuccesses++;
                if (halfOpenSuccesses >= config.halfOpenSuccessesToClose()) {
                    close();
                }
            }
            return;
        }
        if (state != CircuitState.CLOSED) {
            // Completion of a request admitted before the trip; it must not extend the open state.
            return;
        }
        record(failure);
        if (size >= config.minimumRequests() && failureRate() >= config.failureRateThreshold()) {
            open();
        }
    }

    private synchronized void onAbort(boolean halfOpen) {
        if (halfOpen) {
            halfOpenInFlight = Math.max(0, halfOpenInFlight - 1);
        }
    }

    private void record(boolean failure) {
        if (size == outcomes.length) {
            boolean evicted = outcomes[head];
            if (evicted) {
                failures--;
            }
            outcomes[head] = failure;
            head = (head + 1) % outcomes.length;
        } else {
            outcomes[(head + size) % outcomes.length] = failure;
            size++;
        }
        if (failure) {
            failures++;
        }
    }

    private void open() {
        transition(CircuitState.OPEN);
        openedAtNanos = clock.nanoTime();
        trips++;
        halfOpenInFlight = 0;
        halfOpenSuccesses = 0;
    }

    private void close() {
        transition(CircuitState.CLOSED);
        head = 0;
        size = 0;
        failures = 0;
        halfOpenInFlight = 0;
        halfOpenSuccesses = 0;
    }

    private void transition(CircuitState next) {
        CircuitState previous = state;
        if (previous == next) {
            return;
        }
        state = next;
        metrics.breakerStateChanged(config.name(), previous, next, failureRate(), size);
    }

    public synchronized void forceOpen() {
        open();
    }

    public synchronized void forceClose() {
        close();
    }

    public synchronized CircuitState state() {
        return state;
    }

    public synchronized double failureRate() {
        return size == 0 ? 0.0 : (double) failures / size;
    }

    public Config config() {
        return config;
    }

    public synchronized CircuitSnapshot snapshot() {
        long remaining = state == CircuitState.OPEN
                ? Math.max(0, config.openNanos() - (clock.nanoTime() - openedAtNanos))
                : 0;
        return new CircuitSnapshot(config.name(), state, failureRate(), size, trips,
                remaining / 1_000_000);
    }

    private final class Grant implements Permit {

        private final boolean halfOpen;
        private final AtomicBoolean done = new AtomicBoolean();

        private Grant(boolean halfOpen) {
            this.halfOpen = halfOpen;
        }

        @Override
        public void complete(boolean failure) {
            if (done.compareAndSet(false, true)) {
                onResult(halfOpen, failure);
            }
        }

        @Override
        public void abort() {
            if (done.compareAndSet(false, true)) {
                onAbort(halfOpen);
            }
        }
    }
}
