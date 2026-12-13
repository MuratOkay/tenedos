package tr.bitforge.tenedos.core.engine;

import tr.bitforge.tenedos.core.Priority;
import tr.bitforge.tenedos.core.Protocol;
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
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class AdaptiveEngineMirrorTest {

    private static final long MS = 1_000_000L;

    private final MutableClock clock = new MutableClock();
    private final ProxyMetrics metrics = ProxyMetrics.noop();

    private Cluster cluster(String id) {
        List<Endpoint> endpoints = List.of(
                new Endpoint(id + "-1", URI.create("http://" + id + "-1.local:8080"), 1));
        return new Cluster(id, endpoints, LoadBalancers.Strategy.P2C.create(),
                new StaticLimiter("cluster:" + id, 10, clock, metrics),
                new CircuitBreaker(new CircuitBreaker.Config(id, 50, 20, 0.5, 5 * MS, 3, 3),
                        clock, metrics),
                new OutlierDetector(id, OutlierConfig.defaults(), clock, metrics,
                        List.of(id + "-1")),
                clock);
    }

    private AdaptiveEngine engine(MirrorPolicy mirror) {
        RoutePolicy policy = new RoutePolicy(10, 0.5, 1.25, 5_000, RetryPolicy.disabled(), mirror);
        return new AdaptiveEngine(new EngineConfig(100, 0.5),
                new RouteTable(List.of(new Route("api", null, "/api", "primary", policy))),
                List.of(cluster("primary"), cluster("shadow")), clock, new Random(3), metrics);
    }

    private static ProxyRequest request(String mirrorHeader) {
        return ProxyRequest.http("localhost", "/api/orders/1", "GET", Priority.DEFAULT,
                Protocol.HTTP_2, "r", mirrorHeader);
    }

    @Test
    void shouldMirrorToShadowClusterWhenSampled() {
        AdaptiveEngine engine = engine(new MirrorPolicy(true, 100, "shadow", "x-tenedos-mirror"));

        Attempt attempt = engine.begin(request(null));

        assertThat(attempt.mirror()).isTrue();
        assertThat(attempt.mirrorEndpoint().id()).startsWith("shadow");
        attempt.recordMirror(true);
        attempt.complete(200, 3 * MS);

        assertThat(engine.snapshot().routes().get(0).mirrored()).isEqualTo(1);
    }

    @Test
    void shouldNotMirrorWhenDisabledByHeader() {
        AdaptiveEngine engine = engine(new MirrorPolicy(true, 100, "shadow", "x-tenedos-mirror"));

        Attempt attempt = engine.begin(request("false"));
        assertThat(attempt.mirror()).isFalse();
        attempt.close();
    }

    @Test
    void shouldForceMirrorWithHeaderEvenAtZeroPercent() {
        AdaptiveEngine engine = engine(new MirrorPolicy(true, 0, "shadow", "x-tenedos-mirror"));

        Attempt attempt = engine.begin(request("true"));
        assertThat(attempt.mirror()).isTrue();
        attempt.close();
    }

    @Test
    void shouldNotMirrorWhenPolicyDisabled() {
        AdaptiveEngine engine = engine(MirrorPolicy.disabled());

        Attempt attempt = engine.begin(request("true"));
        assertThat(attempt.mirror()).isFalse();
        attempt.close();
    }
}
