package tr.bitforge.tenedos.core.engine;

import tr.bitforge.tenedos.core.FailureKind;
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

class AdaptiveEngineRetryAndPriorityTest {

    private static final long MS = 1_000_000L;

    private final MutableClock clock = new MutableClock();
    private final ProxyMetrics metrics = ProxyMetrics.noop();

    private Cluster cluster(String id, int limit, String... endpointIds) {
        List<Endpoint> endpoints = new ArrayList<>();
        for (String endpointId : endpointIds) {
            endpoints.add(new Endpoint(endpointId, URI.create("http://" + endpointId + ".local:8080"), 1));
        }
        List<String> ids = endpoints.stream().map(Endpoint::id).toList();
        return new Cluster(id, endpoints, LoadBalancers.Strategy.P2C.create(),
                new StaticLimiter("cluster:" + id, limit, clock, metrics),
                new CircuitBreaker(new CircuitBreaker.Config(id, 50, 20, 0.5, 5_000 * MS, 3, 3),
                        clock, metrics),
                new OutlierDetector(id, OutlierConfig.defaults(), clock, metrics, ids),
                clock);
    }

    private AdaptiveEngine engine(Route route, Cluster... clusters) {
        return new AdaptiveEngine(new EngineConfig(100, 0.5), new RouteTable(List.of(route)),
                List.of(clusters), clock, new Random(5), metrics);
    }

    private static RoutePolicy policy(int maxConcurrency, RetryPolicy retry) {
        return new RoutePolicy(maxConcurrency, 0.5, 1.25, 5_000, retry, MirrorPolicy.disabled());
    }

    @Test
    void shouldRetryOnAnotherEndpointAndRespectMaxAttempts() {
        Cluster cluster = cluster("c", 10, "e1", "e2");
        AdaptiveEngine engine = engine(new Route("api", null, "/api", "c",
                policy(10, RetryPolicy.defaults())), cluster);

        Attempt first = engine.begin(ProxyRequest.http("localhost", "/api/orders/1", "GET",
                Priority.DEFAULT, Protocol.HTTP_2, "r", null));
        String failedEndpoint = first.endpoint().id();
        first.fail(FailureKind.CONNECT_FAILURE, 2 * MS);

        Attempt retry = first.retry(FailureKind.CONNECT_FAILURE);
        assertThat(retry).isNotNull();
        assertThat(retry.attemptNumber()).isEqualTo(2);
        assertThat(retry.endpoint().id()).isNotEqualTo(failedEndpoint);

        retry.fail(FailureKind.CONNECT_FAILURE, 2 * MS);
        assertThat(retry.retry(FailureKind.CONNECT_FAILURE)).isNull();
    }

    @Test
    void shouldNotRetryNonIdempotentRequests() {
        Cluster cluster = cluster("c", 10, "e1", "e2");
        AdaptiveEngine engine = engine(new Route("api", null, "/api", "c",
                policy(10, RetryPolicy.defaults())), cluster);

        Attempt attempt = engine.begin(ProxyRequest.http("localhost", "/api/orders", "POST",
                Priority.DEFAULT, Protocol.HTTP_2, "r", null));
        attempt.fail(FailureKind.CONNECT_FAILURE, 2 * MS);

        assertThat(attempt.retry(FailureKind.CONNECT_FAILURE)).isNull();
    }

    @Test
    void shouldNotRetryClientErrors() {
        Cluster cluster = cluster("c", 10, "e1", "e2");
        AdaptiveEngine engine = engine(new Route("api", null, "/api", "c",
                policy(10, RetryPolicy.defaults())), cluster);

        Attempt attempt = engine.begin(ProxyRequest.http("localhost", "/api/orders/1", "GET",
                Priority.DEFAULT, Protocol.HTTP_2, "r", null));
        attempt.fail(FailureKind.CLIENT_ERROR, 2 * MS);

        assertThat(attempt.retry(FailureKind.CLIENT_ERROR)).isNull();
    }

    @Test
    void shouldLetHighPriorityOvershootTheRouteBudget() {
        Cluster cluster = cluster("c", 10, "e1");
        AdaptiveEngine engine = engine(new Route("api", null, "/api", "c",
                policy(4, RetryPolicy.disabled())), cluster);

        for (int i = 0; i < 4; i++) {
            Attempt attempt = engine.begin(ProxyRequest.http("localhost", "/api/orders/1", "GET",
                    Priority.DEFAULT, Protocol.HTTP_2, "r" + i, null));
            assertThat(attempt.forward()).as("normal attempt %d", i).isTrue();
        }

        Attempt normalShed = engine.begin(ProxyRequest.http("localhost", "/api/orders/1", "GET",
                Priority.DEFAULT, Protocol.HTTP_2, "r5", null));
        assertThat(normalShed.shedReason()).isEqualTo(ShedReason.ROUTE_CONCURRENCY);

        Attempt high = engine.begin(ProxyRequest.http("localhost", "/api/orders/1", "GET",
                Priority.HIGH, Protocol.HTTP_2, "r6", null));
        assertThat(high.forward()).isTrue();
        high.close();
    }
}
