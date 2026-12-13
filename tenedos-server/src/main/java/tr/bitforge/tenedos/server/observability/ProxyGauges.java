package tr.bitforge.tenedos.server.observability;

import tr.bitforge.tenedos.core.breaker.CircuitState;
import tr.bitforge.tenedos.core.cluster.Cluster;
import tr.bitforge.tenedos.core.engine.AdaptiveEngine;
import tr.bitforge.tenedos.core.engine.RouteSnapshot;
import tr.bitforge.tenedos.core.limit.LimiterSnapshot;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/** Registers pull-based gauges that always reflect the engine's live state. */
@Component
public class ProxyGauges {

    public ProxyGauges(AdaptiveEngine engine, MeterRegistry registry) {
        for (Cluster cluster : engine.clusters()) {
            Gauge.builder("tenedos.cluster.limit", cluster, value -> value.limiter().limit())
                    .description("Adaptive concurrency limit per cluster")
                    .tag("cluster", cluster.id())
                    .register(registry);
            Gauge.builder("tenedos.cluster.inflight", cluster, value -> value.limiter().inFlight())
                    .description("In-flight upstream requests per cluster")
                    .tag("cluster", cluster.id())
                    .register(registry);
            Gauge.builder("tenedos.cluster.ejected", cluster,
                            value -> value.snapshot().ejectedHosts())
                    .description("Number of ejected hosts per cluster")
                    .tag("cluster", cluster.id())
                    .register(registry);
            Gauge.builder("tenedos.cluster.breaker", cluster,
                            value -> stateValue(value.breaker().state()))
                    .description("Circuit breaker state (0=closed, 1=open, 2=half-open)")
                    .tag("cluster", cluster.id())
                    .register(registry);
            Gauge.builder("tenedos.cluster.failure_rate", cluster,
                            value -> value.breaker().failureRate())
                    .description("Failure rate in the breaker window")
                    .tag("cluster", cluster.id())
                    .register(registry);
        }
        for (RouteSnapshot route : engine.snapshot().routes()) {
            String routeId = route.id();
            Gauge.builder("tenedos.route.inflight", engine,
                            value -> routeLimiter(engine, routeId).map(LimiterSnapshot::inFlight).orElse(0))
                    .description("In-flight requests per route budget")
                    .tag("route", routeId)
                    .register(registry);
        }
    }

    private static java.util.Optional<LimiterSnapshot> routeLimiter(AdaptiveEngine engine, String routeId) {
        for (RouteSnapshot snapshot : engine.snapshot().routes()) {
            if (snapshot.id().equals(routeId)) {
                return java.util.Optional.of(snapshot.limiter());
            }
        }
        return java.util.Optional.empty();
    }

    private static double stateValue(CircuitState state) {
        return switch (state) {
            case CLOSED -> 0;
            case OPEN -> 1;
            case HALF_OPEN -> 2;
        };
    }
}
