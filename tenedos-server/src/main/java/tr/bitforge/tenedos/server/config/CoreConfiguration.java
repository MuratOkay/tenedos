package tr.bitforge.tenedos.server.config;

import tr.bitforge.tenedos.core.Clock;
import tr.bitforge.tenedos.core.FailureKind;
import tr.bitforge.tenedos.core.breaker.CircuitBreaker;
import tr.bitforge.tenedos.core.cluster.Cluster;
import tr.bitforge.tenedos.core.cluster.Endpoint;
import tr.bitforge.tenedos.core.cluster.LoadBalancer;
import tr.bitforge.tenedos.core.cluster.LoadBalancers;
import tr.bitforge.tenedos.core.engine.AdaptiveEngine;
import tr.bitforge.tenedos.core.engine.EngineConfig;
import tr.bitforge.tenedos.core.limit.AimdLimiter;
import tr.bitforge.tenedos.core.limit.ConcurrencyLimiter;
import tr.bitforge.tenedos.core.limit.Gradient2Config;
import tr.bitforge.tenedos.core.limit.Gradient2Limiter;
import tr.bitforge.tenedos.core.limit.StaticLimiter;
import tr.bitforge.tenedos.core.metrics.ProxyMetrics;
import tr.bitforge.tenedos.core.outlier.OutlierConfig;
import tr.bitforge.tenedos.core.outlier.OutlierDetector;
import tr.bitforge.tenedos.core.route.MirrorPolicy;
import tr.bitforge.tenedos.core.route.RetryPolicy;
import tr.bitforge.tenedos.core.route.Route;
import tr.bitforge.tenedos.core.route.RoutePolicy;
import tr.bitforge.tenedos.core.route.RouteTable;
import tr.bitforge.tenedos.server.observability.MicrometerProxyMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/** Translates {@link ProxyProperties} into the framework-free core engine. Fails fast on bad config. */
@Configuration(proxyBeanMethods = false)
public class CoreConfiguration {

    private static final long NANOS_PER_MILLI = 1_000_000L;

    @Bean
    Clock clock() {
        return Clock.system();
    }

    @Bean
    Random random() {
        return new Random();
    }

    @Bean
    ProxyMetrics proxyMetrics(MeterRegistry registry) {
        return new MicrometerProxyMetrics(registry);
    }

    @Bean
    AdaptiveEngine adaptiveEngine(ProxyProperties properties, Clock clock, Random random,
                                  ProxyMetrics metrics) {
        Map<String, Cluster> clusters = new LinkedHashMap<>();
        for (ProxyProperties.Cluster cluster : properties.clusters()) {
            clusters.put(cluster.id(), buildCluster(cluster, clock, metrics));
        }
        List<Route> routes = new ArrayList<>();
        for (ProxyProperties.Route route : properties.routes()) {
            if (!clusters.containsKey(route.cluster())) {
                throw new IllegalStateException("route '" + route.id() + "' references unknown cluster '"
                        + route.cluster() + "'");
            }
            if (route.mirrorEnabled() && route.mirrorCluster() != null
                    && !clusters.containsKey(route.mirrorCluster())) {
                throw new IllegalStateException("route '" + route.id() + "' mirrors into unknown cluster '"
                        + route.mirrorCluster() + "'");
            }
            routes.add(new Route(route.id(), route.host(), route.path(), route.cluster(), routePolicy(route)));
        }
        if (routes.isEmpty()) {
            throw new IllegalStateException("no routes configured under tenedos.routes");
        }
        EngineConfig engineConfig = new EngineConfig(properties.engine().globalMaxConcurrency(),
                properties.engine().globalLowPriorityFactor());
        return new AdaptiveEngine(engineConfig, new RouteTable(routes), clusters.values(),
                clock, random, metrics);
    }

    private Cluster buildCluster(ProxyProperties.Cluster source, Clock clock, ProxyMetrics metrics) {
        List<Endpoint> endpoints = new ArrayList<>();
        List<String> endpointIds = new ArrayList<>();
        for (ProxyProperties.Endpoint endpoint : source.endpoints()) {
            endpoints.add(new Endpoint(endpoint.id(), URI.create(endpoint.uri()), endpoint.weight()));
            endpointIds.add(endpoint.id());
        }
        OutlierConfig outlierConfig = new OutlierConfig(
                source.outlier().consecutive5xx(),
                source.outlier().consecutiveGatewayFailures(),
                source.outlier().consecutiveLocalOriginFailures(),
                source.outlier().baseEjectionMillis() * NANOS_PER_MILLI,
                source.outlier().maxEjectionMillis() * NANOS_PER_MILLI,
                source.outlier().maxEjectionPercent(),
                source.outlier().healthyPanicThreshold(),
                source.outlier().successfulProbesToRecover(),
                source.outlier().maxProbeConcurrency());
        OutlierDetector outlier = new OutlierDetector(source.id(), outlierConfig, clock, metrics, endpointIds);
        CircuitBreaker breaker = new CircuitBreaker(new CircuitBreaker.Config(
                source.id(),
                source.circuit().windowSize(),
                source.circuit().minimumRequests(),
                source.circuit().failureRateThreshold(),
                source.circuit().openMillis() * NANOS_PER_MILLI,
                source.circuit().halfOpenPermits(),
                source.circuit().halfOpenSuccessesToClose()), clock, metrics);
        ConcurrencyLimiter limiter = buildLimiter(source.limiter(), "cluster:" + source.id(), clock, metrics);
        LoadBalancer balancer = LoadBalancers.Strategy.from(source.strategy()).create();
        return new Cluster(source.id(), endpoints, balancer, limiter, breaker, outlier, clock);
    }

    private ConcurrencyLimiter buildLimiter(ProxyProperties.Limiter source, String name, Clock clock,
                                            ProxyMetrics metrics) {
        String algorithm = source.algorithm() == null ? "gradient2"
                : source.algorithm().trim().toLowerCase(Locale.ROOT);
        return switch (algorithm) {
            case "aimd" -> new AimdLimiter(name, clock, metrics, source.initialLimit(), source.minLimit(),
                    source.maxLimit(), source.aimdDecrease());
            case "static" -> new StaticLimiter(name, source.initialLimit(), clock, metrics);
            case "gradient2", "gradient" -> new Gradient2Limiter(name, clock, metrics, new Gradient2Config(
                    source.initialLimit(),
                    source.minLimit(),
                    source.maxLimit(),
                    source.backoffRatio(),
                    source.congestionRatio(),
                    source.congestionBackoff(),
                    0.5,
                    source.queueSize(),
                    new Gradient2Config.Window(256, source.shortWindowMillis()),
                    new Gradient2Config.Window(2_048, source.longWindowMillis())));
            default -> throw new IllegalStateException("unknown limiter algorithm: " + source.algorithm());
        };
    }

    private RoutePolicy routePolicy(ProxyProperties.Route source) {
        Set<FailureKind> retryOn = new LinkedHashSet<>();
        for (String kind : source.retryOn()) {
            retryOn.add(FailureKind.valueOf(kind.trim().toUpperCase(Locale.ROOT)));
        }
        RetryPolicy retry = new RetryPolicy(source.retryEnabled(), source.retryMaxAttempts(),
                source.retryTokenRatio(), source.retryMaxTokens(), retryOn);
        MirrorPolicy mirror = new MirrorPolicy(source.mirrorEnabled(), source.mirrorPercentage(),
                source.mirrorCluster(), source.mirrorHeader());
        return new RoutePolicy(source.maxConcurrency(), source.lowPriorityFactor(),
                source.highPriorityBonus(), source.timeoutMillis(), retry, mirror);
    }
}
