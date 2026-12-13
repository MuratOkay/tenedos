package tr.bitforge.tenedos.server.observability;

import tr.bitforge.tenedos.core.FailureKind;
import tr.bitforge.tenedos.core.Priority;
import tr.bitforge.tenedos.core.Protocol;
import tr.bitforge.tenedos.core.ShedReason;
import tr.bitforge.tenedos.core.breaker.CircuitState;
import tr.bitforge.tenedos.core.metrics.ProxyMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.util.concurrent.TimeUnit;

/**
 * Binds the core metrics SPI to Micrometer. Every meter is tagged by route/cluster/endpoint so the
 * Prometheus output can drive per-route SLOs and per-host ejection dashboards.
 */
public final class MicrometerProxyMetrics implements ProxyMetrics {

    private final MeterRegistry registry;

    public MicrometerProxyMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    private void increment(String name, String... tags) {
        Counter.builder(name).tags(tags).register(registry).increment();
    }

    @Override
    public void requestStarted(String route, Protocol protocol, Priority priority) {
        increment("tenedos.requests.started", "route", route, "protocol", protocol.tag(),
                "priority", priority.name().toLowerCase());
    }

    @Override
    public void requestFinished(String route, Protocol protocol, int status, long latencyNanos,
                                ShedReason shed) {
        String statusTag = Integer.toString(status);
        increment("tenedos.requests", "route", route, "protocol", protocol.tag(), "status", statusTag,
                "shed", shed == null ? "false" : "true");
        if (latencyNanos > 0) {
            Timer.builder("tenedos.request.latency")
                    .description("End-to-end latency of a proxied attempt")
                    .tag("route", route)
                    .tag("protocol", protocol.tag())
                    .tag("status", statusTag)
                    .register(registry)
                    .record(latencyNanos, TimeUnit.NANOSECONDS);
        }
        if (shed != null) {
            increment("tenedos.shed", "route", route, "reason", shed.name().toLowerCase());
        }
    }

    @Override
    public void attemptFailed(String cluster, String endpoint, FailureKind kind) {
        increment("tenedos.attempt.failures", "cluster", cluster, "endpoint", endpoint,
                "kind", kind.name().toLowerCase());
    }

    @Override
    public void endpointEjected(String cluster, String endpoint, int ejectionCount, long ejectionMillis) {
        increment("tenedos.endpoint.ejections", "cluster", cluster, "endpoint", endpoint);
        registry.summary("tenedos.endpoint.ejection.duration", "cluster", cluster, "endpoint", endpoint)
                .record(ejectionMillis / 1_000.0);
    }

    @Override
    public void endpointRecovered(String cluster, String endpoint) {
        increment("tenedos.endpoint.recoveries", "cluster", cluster, "endpoint", endpoint);
    }

    @Override
    public void breakerStateChanged(String cluster, CircuitState from, CircuitState to,
                                    double failureRate, int requestsInWindow) {
        increment("tenedos.breaker.transitions", "cluster", cluster,
                "from", from.tag(), "to", to.tag());
    }

    @Override
    public void limiterChanged(String limiter, String algorithm, int oldLimit, int newLimit, int inFlight) {
        increment("tenedos.limiter.changes", "limiter", limiter, "algorithm", algorithm,
                "direction", newLimit > oldLimit ? "up" : "down");
    }

    @Override
    public void mirrorDecision(String route, String cluster, boolean mirrored, boolean dropped) {
        increment("tenedos.mirror.decisions", "route", route, "cluster", cluster,
                "result", dropped ? "dropped" : "sent");
    }

    @Override
    public void retried(String route, int attempt) {
        increment("tenedos.retries", "route", route, "attempt", Integer.toString(attempt));
    }

    @Override
    public void retryDenied(String route, String reason) {
        increment("tenedos.retry.denied", "route", route, "reason", reason.replace(' ', '_'));
    }
}
