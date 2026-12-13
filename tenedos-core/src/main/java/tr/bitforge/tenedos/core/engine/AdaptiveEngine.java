package tr.bitforge.tenedos.core.engine;

import tr.bitforge.tenedos.core.Clock;
import tr.bitforge.tenedos.core.FailureKind;
import tr.bitforge.tenedos.core.Priority;
import tr.bitforge.tenedos.core.Protocol;
import tr.bitforge.tenedos.core.ShedReason;
import tr.bitforge.tenedos.core.admission.RetryBudget;
import tr.bitforge.tenedos.core.breaker.CircuitBreaker;
import tr.bitforge.tenedos.core.cluster.Cluster;
import tr.bitforge.tenedos.core.cluster.Endpoint;
import tr.bitforge.tenedos.core.limit.ConcurrencyLimiter;
import tr.bitforge.tenedos.core.limit.StaticLimiter;
import tr.bitforge.tenedos.core.metrics.ProxyMetrics;
import tr.bitforge.tenedos.core.route.MirrorPolicy;
import tr.bitforge.tenedos.core.route.RetryPolicy;
import tr.bitforge.tenedos.core.route.Route;
import tr.bitforge.tenedos.core.route.RoutePolicy;
import tr.bitforge.tenedos.core.route.RouteTable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * The load-shedding brain. Single entry point used by every data-plane transport.
 *
 * <p>Admission order (cheapest rejection first, and the order that keeps permits consistent):</p>
 * <ol>
 *   <li>circuit breaker for the cluster</li>
 *   <li>route concurrency budget, shaped by priority</li>
 *   <li>proxy-wide concurrency guard</li>
 *   <li>adaptive concurrency limiter for the cluster (Gradient2/AIMD)</li>
 *   <li>host selection through the outlier detector</li>
 * </ol>
 *
 * <p>Every acquired permit is released by exactly one {@link Attempt} terminal call, feeding the
 * latency/failure signal back into the limiter, breaker and outlier detector.</p>
 */
public final class AdaptiveEngine {

    private final EngineConfig config;
    private final RouteTable routeTable;
    private final Map<String, Cluster> clusters;
    private final Map<String, RouteRuntime> runtimes = new ConcurrentHashMap<>();
    private final Map<String, Double> mirrorOverrides = new ConcurrentHashMap<>();
    private final ConcurrencyLimiter globalLimiter;
    private final Clock clock;
    private final Random random;
    private final ProxyMetrics metrics;

    public AdaptiveEngine(EngineConfig config, RouteTable routeTable, Collection<Cluster> clusters,
                          Clock clock, Random random, ProxyMetrics metrics) {
        this.config = Objects.requireNonNull(config, "config");
        this.routeTable = Objects.requireNonNull(routeTable, "routeTable");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.random = Objects.requireNonNull(random, "random");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        Map<String, Cluster> byId = new LinkedHashMap<>();
        for (Cluster cluster : clusters) {
            byId.put(cluster.id(), cluster);
        }
        this.clusters = Map.copyOf(byId);
        this.globalLimiter = new StaticLimiter("global", config.globalMaxConcurrency(), clock, metrics);
        for (Route route : routeTable.routes()) {
            int limit = route.policy().maxConcurrency();
            int ceiling = Math.max(limit,
                    (int) Math.ceil(limit * route.policy().highPriorityBonus()));
            runtimes.put(route.id(), new RouteRuntime(
                    new StaticLimiter("route:" + route.id(), limit, ceiling, clock, metrics),
                    new RetryBudget(route.policy().retry().tokenRatio(), route.policy().retry().maxTokens())));
        }
    }

    /** Matches the request against the route table and runs admission. */
    public Attempt begin(ProxyRequest request) {
        Route route = routeTable.match(request.host(), request.pathOnly());
        if (route == null) {
            metrics.requestFinished("unmatched", request.protocol(), 404, 0, null);
            return Attempt.noRoute(request);
        }
        return attempt(request, route, 1, Set.of());
    }

    private Attempt attempt(ProxyRequest request, Route route, int attemptNumber, Set<String> excluded) {
        RouteRuntime runtime = runtimes.get(route.id());
        Cluster cluster = clusters.get(route.clusterId());
        if (cluster == null) {
            runtime.sheds.increment();
            metrics.requestFinished(route.id(), request.protocol(), ShedReason.NO_CLUSTER.httpStatus(), 0,
                    ShedReason.NO_CLUSTER);
            return new Attempt(this, request, Attempt.Kind.SHED, route, null, null, ShedReason.NO_CLUSTER,
                    attemptNumber, excluded, Permits.NONE, 0, false, null);
        }
        runtime.attempts.increment();
        metrics.requestStarted(route.id(), request.protocol(), request.priority());

        CircuitBreaker.Permit breakerPermit = cluster.breaker().tryAcquire();
        if (breakerPermit == null) {
            return shed(request, route, cluster, ShedReason.CIRCUIT_OPEN, attemptNumber, runtime, excluded);
        }

        ConcurrencyLimiter routeLimiter = runtime.limiter;
        int routeCeiling = ceiling(routeLimiter.limit(), factor(route.policy(), request.priority()));
        if (!routeLimiter.tryAcquire(routeCeiling)) {
            breakerPermit.abort();
            routeLimiter.onDrop();
            ShedReason reason = request.priority() == Priority.LOW
                    ? ShedReason.LOW_PRIORITY_SHED
                    : ShedReason.ROUTE_CONCURRENCY;
            return shed(request, route, cluster, reason, attemptNumber, runtime, excluded);
        }

        int globalCeiling = request.priority() == Priority.LOW
                ? ceiling(globalLimiter.limit(), config.globalLowPriorityFactor())
                : globalLimiter.limit();
        if (!globalLimiter.tryAcquire(globalCeiling)) {
            routeLimiter.releaseAborted();
            breakerPermit.abort();
            globalLimiter.onDrop();
            return shed(request, route, cluster, ShedReason.GLOBAL_CONCURRENCY, attemptNumber, runtime, excluded);
        }

        if (!cluster.limiter().tryAcquire()) {
            routeLimiter.releaseAborted();
            globalLimiter.releaseAborted();
            breakerPermit.abort();
            cluster.limiter().onDrop();
            return shed(request, route, cluster, ShedReason.CLUSTER_CONCURRENCY, attemptNumber, runtime, excluded);
        }

        Endpoint endpoint = cluster.pick(random, excluded);
        if (endpoint == null) {
            routeLimiter.releaseAborted();
            globalLimiter.releaseAborted();
            cluster.limiter().releaseAborted();
            breakerPermit.abort();
            return shed(request, route, cluster, ShedReason.NO_HEALTHY_ENDPOINTS, attemptNumber, runtime, excluded);
        }

        boolean mirror = false;
        Endpoint mirrorEndpoint = null;
        if (attemptNumber == 1 && request.protocol() != Protocol.GRPC && route.policy().mirror().enabled()) {
            mirror = mirrorRequested(route, request);
            if (mirror) {
                String mirrorClusterId = route.policy().mirror().clusterId() == null
                        ? route.clusterId()
                        : route.policy().mirror().clusterId();
                Cluster mirrorCluster = clusters.get(mirrorClusterId);
                mirrorEndpoint = mirrorCluster == null ? null : mirrorCluster.preview(random);
                mirror = mirrorEndpoint != null;
            }
        }

        return new Attempt(this, request, Attempt.Kind.FORWARD, route, cluster, endpoint, null, attemptNumber,
                excluded, new Permits(routeLimiter, globalLimiter, cluster.limiter(), breakerPermit),
                clock.nanoTime(), mirror, mirrorEndpoint);
    }

    private Attempt shed(ProxyRequest request, Route route, Cluster cluster, ShedReason reason,
                         int attemptNumber, RouteRuntime runtime, Set<String> excluded) {
        runtime.sheds.increment();
        metrics.requestFinished(route.id(), request.protocol(), reason.httpStatus(), 0, reason);
        return new Attempt(this, request, Attempt.Kind.SHED, route, cluster, null, reason, attemptNumber,
                excluded, Permits.NONE, 0, false, null);
    }

    /** Called by {@link Attempt#retry(FailureKind)} after a transport failure. */
    Attempt retry(Attempt previous, FailureKind failure) {
        Route route = previous.route();
        RetryPolicy policy = route.policy().retry();
        if (!policy.allows(failure)) {
            return null;
        }
        if (previous.attemptNumber() >= policy.maxAttempts()) {
            metrics.retryDenied(route.id(), "max attempts reached");
            return null;
        }
        if (!previous.request().idempotent()) {
            metrics.retryDenied(route.id(), "non-idempotent request");
            return null;
        }
        RouteRuntime runtime = runtimes.get(route.id());
        if (runtime == null || !runtime.retryBudget.tryConsume()) {
            metrics.retryDenied(route.id(), "retry budget exhausted");
            return null;
        }
        Set<String> excluded = new HashSet<>(previous.excludedEndpoints());
        if (previous.endpoint() != null) {
            excluded.add(previous.endpoint().id());
        }
        runtime.retries.increment();
        metrics.retried(route.id(), previous.attemptNumber() + 1);
        return attempt(previous.request(), route, previous.attemptNumber() + 1, Set.copyOf(excluded));
    }

    private boolean mirrorRequested(Route route, ProxyRequest request) {
        MirrorPolicy policy = route.policy().mirror();
        if (!policy.enabled()) {
            return false;
        }
        Boolean forced = policy.headerOverride(request.mirrorHeader());
        if (forced != null) {
            return forced;
        }
        double percentage = mirrorOverrides.getOrDefault(route.id(), policy.percentage());
        return percentage > 0 && random.nextDouble(100.0) < percentage;
    }

    private static double factor(RoutePolicy policy, Priority priority) {
        return switch (priority) {
            case LOW -> policy.lowPriorityFactor();
            case HIGH -> policy.highPriorityBonus();
            case DEFAULT -> 1.0;
        };
    }

    private static int ceiling(int limit, double factor) {
        return Math.max(1, (int) Math.floor(limit * factor));
    }

    void mirrorRecorded(Route route) {
        RouteRuntime runtime = runtimes.get(route.id());
        if (runtime != null) {
            runtime.mirrored.increment();
        }
    }

    RetryBudget retryBudget(Route route) {
        return Objects.requireNonNull(runtimes.get(route.id()), "route runtime").retryBudget;
    }

    ProxyMetrics metrics() {
        return metrics;
    }

    long nowNanos() {
        return clock.nanoTime();
    }

    /** Periodic maintenance: advance expired ejections into the probing phase. */
    public void maintenance() {
        for (Cluster cluster : clusters.values()) {
            cluster.outlier().sweep();
        }
    }

    public EngineSnapshot snapshot() {
        List<RouteSnapshot> routeSnapshots = new ArrayList<>();
        for (Route route : routeTable.routes()) {
            RouteRuntime runtime = runtimes.get(route.id());
            routeSnapshots.add(new RouteSnapshot(
                    route.id(),
                    route.clusterId(),
                    (route.host() == null ? "*" : route.host()) + route.pathPrefix(),
                    route.policy().maxConcurrency(),
                    runtime.limiter.snapshot(),
                    runtime.attempts.sum(),
                    runtime.sheds.sum(),
                    runtime.retries.sum(),
                    runtime.mirrored.sum()));
        }
        List<tr.bitforge.tenedos.core.cluster.ClusterSnapshot> clusterSnapshots = new ArrayList<>();
        for (Cluster cluster : clusters.values()) {
            clusterSnapshots.add(cluster.snapshot());
        }
        return new EngineSnapshot(System.currentTimeMillis(), globalLimiter.snapshot(),
                List.copyOf(routeSnapshots), List.copyOf(clusterSnapshots));
    }

    public RouteTable routeTable() {
        return routeTable;
    }

    public List<Cluster> clusters() {
        return List.copyOf(clusters.values());
    }

    public Cluster cluster(String clusterId) {
        return clusters.get(clusterId);
    }

    public boolean setMirrorPercentage(String routeId, double percentage) {
        if (routeTable.byId(routeId) == null || percentage < 0 || percentage > 100) {
            return false;
        }
        mirrorOverrides.put(routeId, percentage);
        return true;
    }

    public double mirrorPercentage(String routeId) {
        Route route = routeTable.byId(routeId);
        if (route == null) {
            return -1;
        }
        return mirrorOverrides.getOrDefault(routeId, route.policy().mirror().percentage());
    }

    public boolean forceClusterLimit(String clusterId, int limit) {
        Cluster cluster = clusters.get(clusterId);
        if (cluster == null || limit < 1) {
            return false;
        }
        cluster.limiter().forceLimit(limit);
        return true;
    }

    private static final class RouteRuntime {

        private final ConcurrencyLimiter limiter;
        private final RetryBudget retryBudget;
        private final LongAdder attempts = new LongAdder();
        private final LongAdder sheds = new LongAdder();
        private final LongAdder retries = new LongAdder();
        private final LongAdder mirrored = new LongAdder();

        private RouteRuntime(ConcurrencyLimiter limiter, RetryBudget retryBudget) {
            this.limiter = limiter;
            this.retryBudget = retryBudget;
        }
    }
}
