package tr.bitforge.tenedos.core.limit;

import tr.bitforge.tenedos.core.metrics.ProxyMetrics;
import tr.bitforge.tenedos.core.support.MutableClock;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AimdLimiterTest {

    private final MutableClock clock = new MutableClock();

    @Test
    void shouldIncreaseAdditivelyAndDecreaseMultiplicatively() {
        AimdLimiter limiter = new AimdLimiter("aimd", clock, ProxyMetrics.noop(), 10, 2, 100, 0.5);

        for (int i = 0; i < 20; i++) {
            assertThat(limiter.tryAcquire()).isTrue();
            limiter.onSuccess(5_000_000);
        }
        int afterGrowth = limiter.limit();
        assertThat(afterGrowth).isGreaterThan(10);

        assertThat(limiter.tryAcquire()).isTrue();
        limiter.onFailure();
        assertThat(limiter.limit()).isEqualTo((int) Math.round(afterGrowth * 0.5));
    }

    @Test
    void shouldNotGoBelowMinimum() {
        AimdLimiter limiter = new AimdLimiter("aimd", clock, ProxyMetrics.noop(), 4, 2, 100, 0.5);
        for (int i = 0; i < 20; i++) {
            if (limiter.tryAcquire()) {
                limiter.onFailure();
            }
        }
        assertThat(limiter.limit()).isGreaterThanOrEqualTo(2);
    }
}
