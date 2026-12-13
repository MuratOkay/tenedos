package tr.bitforge.tenedos.core.engine;

import tr.bitforge.tenedos.core.Priority;
import tr.bitforge.tenedos.core.Protocol;
import tr.bitforge.tenedos.core.ShedReason;
import tr.bitforge.tenedos.core.breaker.CircuitBreaker;
import tr.bitforge.tenedos.core.cluster.Cluster;
import tr.bitforge.tenedos.core.cluster.Endpoint;
import tr.bitforge.tenedos.core.cluster.LoadBalancers;
import tr.bitforge.tenedos.core.limit.StaticLimiter;
import tr.bitforge.tenedos.core.metrics.ProxyMetrics;
import tr.bitforge.tenedos.core.outlier.OutlierConfig;
import tr.bitforge.tenedos.core.outlier.OutlierDetector;
import tr.bitforge.tenedos.core.route.MirrorPolicy;
import tr.bitforge.tenedos.core.route.RetryPolicy;
import tr.bitforge.tenedos.core.route.Route;
import tr.bitforge.tenedos.core.route.RoutePolicy;
import tr.bitforge.tenedos.core.route.RouteTable;
import tr.bitforge.tenedos.core.support.MutableClock;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class AdaptiveEngineTest {

    private static final long MS = 1_000_000L;

    private final MutableClock clock = new MutableClock();
    private final ProxyMetrics metrics = ProxyMetrics.noop();

    private Cluster cluster(String id, int limit, OutlierConfig outlierConfig, String... endpointIds) {
        List<Endpoint> endpoints = new ArrayList<>();
        for (String endpointId : endpointIds) {
            endpoints.add(new Endpoint(endpointId, URI.create("http://" + endpointId + ".local:8080"), 1));
        }
        List<String> ids = endpoints.stream().map(Endpoint::id).toList();
        return new Cluster(id, endpoints, LoadBalancers.Strategy.P2C.create(),
                new StaticLimiter("cluster:" + id, limit, clock, metrics),
                new CircuitBreaker(new CircuitBreaker.Config(id, 50, 20, 0.5, 5_000 * MS, 3, 3),
                        clock, metrics),
                new OutlierDetector(id, outlierConfig, clock, metrics, ids),
                clock);
    }

    private Cluster cluster(String id, int limit, String... endpointIds) {
        return cluster(id, limit, OutlierConfig.defaults(), endpointIds);
    }

    private RoutePolicy policy(int maxConcurrency, RetryPolicy retry) {
        return new RoutePolicy(maxConcurrency, 0.5, 1.25, 5_000, retry, MirrorPolicy.disabled());
    }

    private AdaptiveEngine engine(Route route, Cluster... clusters) {
        return new AdaptiveEngine(new EngineConfig(100, 0.5), new RouteTable(List.of(route)),
                List.of(clusters), clock, new Random(11), metrics);
    }

    private static ProxyRequest get() {
        return ProxyRequest.http("localhost", "/api/orders/1", "GET", Priority.DEFAULT,
                Protocol.HTTP_2, "req-1", null);
    }

    private static ProxyRequest lowPriority() {
        return ProxyRequest.http("localhost", "/api/orders/1", "GET", Priority.LOW,
                Protocol.HTTP_2, "req-low", null);
    }

    @Test
    void shouldReportUnknownRoute() {
        AdaptiveEngine engine = engine(new Route("api", null, "/api", "c", policy(10, RetryPolicy.disabled())),
                cluster("c", 10, "e1"));

        Attempt attempt = engine.begin(ProxyRequest.http("localhost", "/nope", "GET", Priority.DEFAULT,
                Protocol.HTTP_1_1, "r", null));

        assertThat(attempt.noRoute()).isTrue();
        attempt.close();
    }

    @Test
    void shouldForwardAndReleasePermits() {
        Cluster cluster = cluster("c", 10, "e1");
        AdaptiveEngine engine = engine(new Route("api", null, "/api", "c", policy(10, RetryPolicy.disabled())),
                cluster);

        Attempt attempt = engine.begin(get());
        assertThat(attempt.forward()).isTrue();
        assertThat(attempt.endpoint()).isNotNull();
        assertThat(attempt.endpoint().inFlight()).isEqualTo(1);
        assertThat(cluster.limiter().inFlight()).isEqualTo(1);

        attempt.complete(200, 12 * MS);

        assertThat(attempt.endpoint().inFlight()).isZero();
        assertThat(cluster.limiter().inFlight()).isZero();
        assertThat(attempt.endpoint().ewmaRttNanos()).isEqualTo(12 * MS);
    }

    @Test
    void shouldShedWhenAdaptiveClusterLimitIsReached() {
        Cluster cluster = cluster("c", 1, "e1", "e2");
        AdaptiveEngine engine = engine(new Route("api", null, "/api", "c", policy(10, RetryPolicy.disabled())),
                cluster);

        Attempt first = engine.begin(get());
        assertThat(first.forward()).isTrue();

        Attempt second = engine.begin(get());
        assertThat(second.shed()).isTrue();
        assertThat(second.shedReason()).isEqualTo(ShedReason.CLUSTER_CONCURRENCY);

        first.close();
        Attempt third = engine.begin(get());
        assertThat(third.forward()).isTrue();
        third.close();
    }

    @Test
    void shouldShedLowPriorityAtHalfOfTheRouteBudget() {
        Cluster cluster = cluster("c", 10, "e1");
        AdaptiveEngine engine = engine(new Route("api", null, "/api", "c", policy(4, RetryPolicy.disabled())),
                cluster);

        Attempt a = engine.begin(lowPriority());
        Attempt b = engine.begin(lowPriority());
        assertThat(a.forward()).isTrue();
        assertThat(b.forward()).isTrue();

        Attempt shed = engine.begin(lowPriority());
        assertThat(shed.shed()).isTrue();
        assertThat(shed.shedReason()).isEqualTo(ShedReason.LOW_PRIORITY_SHED);

        // default priority still fits into the remaining route budget
        Attempt normal = engine.begin(get());
        assertThat(normal.forward()).isTrue();

        a.close();
        b.close();
        normal.close();
    }

    @Test
    void shouldShedWithCircuitOpen() {
        Cluster cluster = cluster("c", 10, "e1");
        AdaptiveEngine engine = engine(new Route("api", null, "/api", "c", policy(10, RetryPolicy.disabled())),
                cluster);
        cluster.breaker().forceOpen();

        Attempt attempt = engine.begin(get());

        assertThat(attempt.shed()).isTrue();
        assertThat(attempt.shedReason()).isEqualTo(ShedReason.CIRCUIT_OPEN);
        assertThat(engine.snapshot().routes().get(0).sheds()).isEqualTo(1);
    }

    @Test
    void shouldShedWhenEveryHostIsEjected() {
        OutlierConfig aggressive = new OutlierConfig(1, 1, 1, 100 * MS, 1_000 * MS, 1.0, 0.0, 1, 1);
        Cluster cluster = cluster("c", 10, aggressive, "e1");
        AdaptiveEngine engine = engine(new Route("api", null, "/api", "c", policy(10, RetryPolicy.disabled())),
                cluster);

        assertThat(cluster.outlier().forceEject("e1")).isTrue();

        Attempt attempt = engine.begin(get());
        assertThat(attempt.shed()).isTrue();
        assertThat(attempt.shedReason()).isEqualTo(ShedReason.NO_HEALTHY_ENDPOINTS);
    }
}
