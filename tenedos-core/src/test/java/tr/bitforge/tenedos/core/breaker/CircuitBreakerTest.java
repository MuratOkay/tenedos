package tr.bitforge.tenedos.core.breaker;

import tr.bitforge.tenedos.core.metrics.ProxyMetrics;
import tr.bitforge.tenedos.core.support.MutableClock;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CircuitBreakerTest {

    private final MutableClock clock = new MutableClock();

    private CircuitBreaker breaker() {
        return new CircuitBreaker(
                new CircuitBreaker.Config("test", 10, 4, 0.5, 1_000_000_000L, 2, 2),
                clock, ProxyMetrics.noop());
    }

    private void result(CircuitBreaker breaker, boolean failure) {
        CircuitBreaker.Permit permit = breaker.tryAcquire();
        assertThat(permit).isNotNull();
        permit.complete(failure);
    }

    @Test
    void shouldTripWhenFailureRateExceedsThreshold() {
        CircuitBreaker breaker = breaker();

        result(breaker, true);
        result(breaker, true);
        result(breaker, true);
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED); // fewer than minimumRequests
        result(breaker, false);

        assertThat(breaker.state()).isEqualTo(CircuitState.OPEN);
        assertThat(breaker.tryAcquire()).isNull();
    }

    @Test
    void shouldRejectWhileOpenAndHalfOpenAfterTimeout() {
        CircuitBreaker breaker = breaker();
        breaker.forceOpen();

        assertThat(breaker.tryAcquire()).isNull();

        clock.advanceMillis(1_000);
        CircuitBreaker.Permit permit = breaker.tryAcquire();
        assertThat(permit).isNotNull();
        assertThat(breaker.state()).isEqualTo(CircuitState.HALF_OPEN);
        permit.abort();
    }

    @Test
    void shouldCloseAfterEnoughHalfOpenSuccesses() {
        CircuitBreaker breaker = breaker();
        breaker.forceOpen();
        clock.advanceMillis(1_000);

        result(breaker, false);
        assertThat(breaker.state()).isEqualTo(CircuitState.HALF_OPEN);
        result(breaker, false);

        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(breaker.failureRate()).isZero();
    }

    @Test
    void shouldReopenOnHalfOpenFailure() {
        CircuitBreaker breaker = breaker();
        breaker.forceOpen();
        clock.advanceMillis(1_000);

        result(breaker, true);

        assertThat(breaker.state()).isEqualTo(CircuitState.OPEN);
        assertThat(breaker.tryAcquire()).isNull();
    }

    @Test
    void shouldNotLetLateCompletionsCorruptHalfOpenAccounting() {
        CircuitBreaker breaker = breaker();
        CircuitBreaker.Permit stale = breaker.tryAcquire();
        assertThat(stale).isNotNull();

        breaker.forceOpen();
        clock.advanceMillis(1_000);

        CircuitBreaker.Permit probe = breaker.tryAcquire();
        assertThat(probe).isNotNull();
        assertThat(breaker.state()).isEqualTo(CircuitState.HALF_OPEN);

        // a request admitted before the trip finishes now: must not consume a probe slot
        stale.complete(true);
        assertThat(breaker.state()).isEqualTo(CircuitState.HALF_OPEN);

        CircuitBreaker.Permit secondProbe = breaker.tryAcquire();
        assertThat(secondProbe).isNotNull(); // halfOpenPermits = 2
        assertThat(breaker.tryAcquire()).isNull();

        probe.abort();
        secondProbe.abort();
    }

    @Test
    void shouldForceOpenAndClose() {
        CircuitBreaker breaker = breaker();
        breaker.forceOpen();
        assertThat(breaker.state()).isEqualTo(CircuitState.OPEN);
        breaker.forceClose();
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(breaker.snapshot().requestsInWindow()).isZero();
    }
}
