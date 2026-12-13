package tr.bitforge.tenedos.core.limit;

import tr.bitforge.tenedos.core.metrics.ProxyMetrics;
import tr.bitforge.tenedos.core.support.MutableClock;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class Gradient2LimiterTest {

    private static final long MS = 1_000_000L;

    private final MutableClock clock = new MutableClock();

    private Gradient2Limiter limiter(Gradient2Config config) {
        return new Gradient2Limiter("test", clock, ProxyMetrics.noop(), config);
    }

    private void success(Gradient2Limiter limiter, long rttMillis) {
        assertThat(limiter.tryAcquire()).isTrue();
        clock.advanceMillis(rttMillis);
        limiter.onSuccess(rttMillis * MS);
    }

    @Test
    void shouldGrowLimitWhenLatencyStaysAtBaseline() {
        Gradient2Limiter limiter = limiter(Gradient2Config.defaults());
        int initial = limiter.limit();

        for (int i = 0; i < 20; i++) {
            success(limiter, 10);
        }

        // gradient == 1, so every completed request adds queueSize (4)
        assertThat(limiter.limit()).isGreaterThan(initial + 40);
    }

    @Test
    void shouldShrinkLimitOnExplicitDrop() {
        Gradient2Limiter limiter = limiter(Gradient2Config.defaults());
        int initial = limiter.limit();

        assertThat(limiter.tryAcquire()).isTrue();
        limiter.onFailure();

        assertThat(limiter.limit()).isLessThan(initial);
    }

    @Test
    void shouldShrinkLimitWhenLatencyInflatesWithoutErrors() {
        Gradient2Limiter limiter = limiter(Gradient2Config.defaults());

        for (int i = 0; i < 10; i++) {
            success(limiter, 10);
        }
        int afterWarmup = limiter.limit();

        // leave the 1s short window so the low-latency samples age out, then serve slow requests
        clock.advanceMillis(1_100);
        for (int i = 0; i < 6; i++) {
            success(limiter, 100);
        }

        assertThat(limiter.limit()).isLessThan(afterWarmup);
    }

    @Test
    void shouldNeverExceedConfiguredBounds() {
        Gradient2Limiter limiter = limiter(Gradient2Config.defaults());
        limiter.forceLimit(100_000);
        assertThat(limiter.limit()).isEqualTo(512);

        limiter.forceLimit(1);
        assertThat(limiter.limit()).isEqualTo(8);
    }

    @Test
    void shouldDenyAcquisitionAboveLimit() {
        Gradient2Config config = new Gradient2Config(2, 1, 10, 0.9, 2.0, 0.95, 0.5, 1,
                new Gradient2Config.Window(16, 1_000), new Gradient2Config.Window(16, 10_000));
        Gradient2Limiter limiter = limiter(config);

        assertThat(limiter.tryAcquire()).isTrue();
        assertThat(limiter.tryAcquire()).isTrue();
        assertThat(limiter.tryAcquire()).isFalse();
        assertThat(limiter.inFlight()).isEqualTo(2);

        limiter.onDrop();
        assertThat(limiter.inFlight()).isEqualTo(2);
    }

    @Test
    void shouldRespectPriorityCeiling() {
        Gradient2Config config = new Gradient2Config(2, 1, 10, 0.9, 2.0, 0.95, 0.5, 1,
                new Gradient2Config.Window(16, 1_000), new Gradient2Config.Window(16, 10_000));
        Gradient2Limiter limiter = limiter(config);

        assertThat(limiter.tryAcquire()).isTrue();
        assertThat(limiter.tryAcquire()).isTrue();
        assertThat(limiter.tryAcquire()).isFalse(); // own limit reached

        assertThat(limiter.tryAcquire(4)).isTrue();  // high-priority overshoot
        assertThat(limiter.tryAcquire(4)).isTrue();
        assertThat(limiter.tryAcquire(4)).isFalse(); // ceiling respected
        assertThat(limiter.tryAcquire(3)).isFalse(); // lower ceiling also respected
    }
}
