package tr.bitforge.tenedos.core.metrics;

import tr.bitforge.tenedos.core.FailureKind;
import tr.bitforge.tenedos.core.Priority;
import tr.bitforge.tenedos.core.Protocol;
import tr.bitforge.tenedos.core.ShedReason;
import tr.bitforge.tenedos.core.breaker.CircuitState;

/**
 * Metrics SPI. The core module has no Micrometer dependency so that the algorithms stay
 * framework-free and unit-testable; {@code tenedos-server} binds this to Micrometer.
 */
public interface ProxyMetrics {

    default void requestStarted(String route, Protocol protocol, Priority priority) {
    }

    default void requestFinished(String route, Protocol protocol, int status, long latencyNanos,
                                 ShedReason shed) {
    }

    default void attemptFailed(String cluster, String endpoint, FailureKind kind) {
    }

    default void endpointEjected(String cluster, String endpoint, int ejectionCount, long ejectionMillis) {
    }

    default void endpointRecovered(String cluster, String endpoint) {
    }

    default void breakerStateChanged(String cluster, CircuitState from, CircuitState to,
                                     double failureRate, int requestsInWindow) {
    }

    default void limiterChanged(String limiter, String algorithm, int oldLimit, int newLimit, int inFlight) {
    }

    default void mirrorDecision(String route, String cluster, boolean mirrored, boolean dropped) {
    }

    default void retried(String route, int attempt) {
    }

    default void retryDenied(String route, String reason) {
    }

    static ProxyMetrics noop() {
        return new ProxyMetrics() {
        };
    }
}
