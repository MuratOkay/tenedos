package tr.bitforge.tenedos.core.outlier;

import tr.bitforge.tenedos.core.FailureKind;
import tr.bitforge.tenedos.core.metrics.ProxyMetrics;
import tr.bitforge.tenedos.core.support.MutableClock;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OutlierDetectorTest {

    private static final long MS = 1_000_000L;

    private final MutableClock clock = new MutableClock();
    private final OutlierConfig config = new OutlierConfig(
            2, 2, 2,
            100 * MS, 1_000 * MS,
            0.5, 0.5, 2, 1);

    private OutlierDetector detector(String... ids) {
        return new OutlierDetector("c", config, clock, ProxyMetrics.noop(), List.of(ids));
    }

    @Test
    void shouldEjectAfterConsecutiveServerErrors() {
        OutlierDetector detector = detector("a", "b", "c", "d");

        detector.recordFailure("a", FailureKind.HTTP_5XX, 500);
        assertThat(detector.health("a").ejected()).isFalse();
        detector.recordFailure("a", FailureKind.HTTP_5XX, 500);

        assertThat(detector.health("a").ejected()).isTrue();
        assertThat(detector.isSelectable("a", clock.nanoTime())).isFalse();
    }

    @Test
    void shouldTurnIntoProbeAfterEjectionExpiresAndRecover() {
        OutlierDetector detector = detector("a", "b", "c", "d");
        detector.forceEject("a");
        assertThat(detector.isSelectable("a", clock.nanoTime())).isFalse();

        clock.advanceMillis(100);
        assertThat(detector.isSelectable("a", clock.nanoTime())).isTrue();
        assertThat(detector.health("a").probing()).isTrue();

        // only maxProbeConcurrency requests may probe
        assertThat(detector.tryStartRequest("a", clock.nanoTime())).isTrue();
        assertThat(detector.tryStartRequest("a", clock.nanoTime())).isFalse();

        detector.recordSuccess("a");
        detector.recordSuccess("a");

        HostHealth health = detector.health("a");
        assertThat(health.probing()).isFalse();
        assertThat(health.ejectionCount()).isZero();
    }

    @Test
    void shouldReEjectWhenProbeFails() {
        OutlierDetector detector = detector("a", "b", "c", "d");
        detector.forceEject("a");
        clock.advanceMillis(100);
        assertThat(detector.tryStartRequest("a", clock.nanoTime())).isTrue();

        detector.recordFailure("a", FailureKind.TIMEOUT, 0);

        assertThat(detector.health("a").ejected()).isTrue();
        assertThat(detector.isSelectable("a", clock.nanoTime())).isFalse();
    }

    @Test
    void shouldNeverEjectMoreThanMaxEjectionPercent() {
        OutlierDetector detector = detector("a", "b");
        assertThat(detector.forceEject("a")).isTrue();
        // 1 of 2 is already 50%; the second ejection would exceed the cap
        assertThat(detector.forceEject("b")).isFalse();
    }

    @Test
    void shouldIgnoreClientErrorsAndRateLimits() {
        OutlierDetector detector = detector("a", "b");
        detector.recordFailure("a", FailureKind.CLIENT_ERROR, 404);
        detector.recordFailure("a", FailureKind.HTTP_429, 429);
        detector.recordFailure("a", FailureKind.HTTP_429, 429);

        assertThat(detector.health("a").ejected()).isFalse();
        assertThat(detector.health("a").consecutiveFailures()).isZero();
    }

    @Test
    void shouldEjectAfterLocalOriginFailures() {
        OutlierDetector detector = detector("a", "b");
        detector.recordFailure("a", FailureKind.CONNECT_FAILURE, 0);
        detector.recordFailure("a", FailureKind.TIMEOUT, 0);

        assertThat(detector.health("a").ejected()).isTrue();
    }

    @Test
    void shouldResetConsecutiveCountersOnSuccess() {
        OutlierDetector detector = detector("a", "b");
        detector.recordFailure("a", FailureKind.HTTP_5XX, 500);
        detector.recordSuccess("a");
        detector.recordFailure("a", FailureKind.HTTP_5XX, 500);

        assertThat(detector.health("a").ejected()).isFalse();
    }
}
