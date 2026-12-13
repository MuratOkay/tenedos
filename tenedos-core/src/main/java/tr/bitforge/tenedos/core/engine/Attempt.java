package tr.bitforge.tenedos.core.engine;

import tr.bitforge.tenedos.core.FailureKind;
import tr.bitforge.tenedos.core.Protocol;
import tr.bitforge.tenedos.core.ShedReason;
import tr.bitforge.tenedos.core.cluster.Cluster;
import tr.bitforge.tenedos.core.cluster.Endpoint;
import tr.bitforge.tenedos.core.outlier.OutlierDetector;
import tr.bitforge.tenedos.core.route.Route;

import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One request attempt, as seen by a transport.
 *
 * <p>Typical transport flow:</p>
 * <pre>{@code
 * try (Attempt attempt = engine.begin(request)) {
 *     if (attempt.noRoute()) return 404;
 *     if (attempt.shed()) return shedResponse(attempt.shedReason());
 *     var response = upstream.send(attempt.endpoint().resolve(request.path()));
 *     attempt.complete(response.status(), rttNanos);
 *     return response;
 * }
 * }</pre>
 *
 * <p>Exactly one of {@link #complete(int, long)}, {@link #fail(FailureKind, long)} or
 * {@link #close()} releases the permits; all are idempotent.</p>
 */
public final class Attempt implements AutoCloseable {

    public enum Kind {
        FORWARD,
        SHED,
        NO_ROUTE
    }

    private final AdaptiveEngine engine;
    private final ProxyRequest request;
    private final Kind kind;
    private final Route route;
    private final Cluster cluster;
    private final Endpoint endpoint;
    private final ShedReason shedReason;
    private final int attemptNumber;
    private final Set<String> excludedEndpoints;
    private final Permits permits;
    private final long startNanos;
    private final boolean mirror;
    private final Endpoint mirrorEndpoint;
    private final AtomicBoolean finished = new AtomicBoolean();
    private final AtomicBoolean mirrorReported = new AtomicBoolean();

    Attempt(AdaptiveEngine engine, ProxyRequest request, Kind kind, Route route, Cluster cluster,
            Endpoint endpoint, ShedReason shedReason, int attemptNumber, Set<String> excludedEndpoints,
            Permits permits, long startNanos, boolean mirror, Endpoint mirrorEndpoint) {
        this.engine = engine;
        this.request = request;
        this.kind = kind;
        this.route = route;
        this.cluster = cluster;
        this.endpoint = endpoint;
        this.shedReason = shedReason;
        this.attemptNumber = attemptNumber;
        this.excludedEndpoints = excludedEndpoints;
        this.permits = permits;
        this.startNanos = startNanos;
        this.mirror = mirror;
        this.mirrorEndpoint = mirrorEndpoint;
    }

    static Attempt noRoute(ProxyRequest request) {
        return new Attempt(null, request, Kind.NO_ROUTE, null, null, null, null, 1, Set.of(),
                Permits.NONE, 0, false, null);
    }

    public Kind kind() {
        return kind;
    }

    public boolean forward() {
        return kind == Kind.FORWARD;
    }

    public boolean shed() {
        return kind == Kind.SHED;
    }

    public boolean noRoute() {
        return kind == Kind.NO_ROUTE;
    }

    public ShedReason shedReason() {
        return shedReason;
    }

    public ProxyRequest request() {
        return request;
    }

    public Route route() {
        return route;
    }

    public Cluster cluster() {
        return cluster;
    }

    public Endpoint endpoint() {
        return endpoint;
    }

    public int attemptNumber() {
        return attemptNumber;
    }

    public Set<String> excludedEndpoints() {
        return excludedEndpoints;
    }

    public long startNanos() {
        return startNanos;
    }

    public boolean mirror() {
        return mirror;
    }

    public Endpoint mirrorEndpoint() {
        return mirrorEndpoint;
    }

    public Protocol protocol() {
        return request.protocol();
    }

    /** Reports a response from the upstream and releases all permits. */
    public void complete(int status, long rttNanos) {
        if (!finished.compareAndSet(false, true) || permits == Permits.NONE) {
            return;
        }
        OutlierDetector outlier = cluster.outlier();
        FailureKind failure = FailureKind.fromHttpStatus(status);
        boolean endpointFault = failure != null && failure.isEndpointFault();
        boolean overload = failure == FailureKind.HTTP_429;

        if (endpointFault || overload) {
            permits.cluster().onFailure();
            permits.route().onFailure();
            permits.global().onFailure();
            endpoint.onFailure();
            outlier.recordFailure(endpoint.id(), failure, status);
            permits.breaker().complete(true);
            engine.metrics().attemptFailed(cluster.id(), endpoint.id(), failure);
        } else {
            permits.cluster().onSuccess(rttNanos);
            permits.route().onSuccess(rttNanos);
            permits.global().onSuccess(rttNanos);
            endpoint.onSuccess(rttNanos);
            outlier.recordSuccess(endpoint.id());
            permits.breaker().complete(false);
            if (failure == null) {
                engine.retryBudget(route).recordSuccess();
            }
        }
        engine.metrics().requestFinished(route.id(), request.protocol(), status, rttNanos, null);
    }

    /** Reports a transport-level failure (no HTTP response) and releases all permits. */
    public void fail(FailureKind failure, long rttNanos) {
        if (!finished.compareAndSet(false, true) || permits == Permits.NONE) {
            return;
        }
        permits.cluster().onFailure();
        permits.route().onFailure();
        permits.global().onFailure();
        endpoint.onFailure();
        cluster.outlier().recordFailure(endpoint.id(), failure, 0);
        permits.breaker().complete(true);
        engine.metrics().attemptFailed(cluster.id(), endpoint.id(), failure);
        engine.metrics().requestFinished(route.id(), request.protocol(), 502, rttNanos, null);
    }

    /**
     * Requests a retry on a different host. Must be called after {@link #fail(FailureKind, long)}.
     *
     * @return the new attempt, or {@code null} if policy/budget/idempotency forbid a retry.
     */
    public Attempt retry(FailureKind failure) {
        return engine.retry(this, failure);
    }

    /** Records the mirror decision once, for metrics and admin counters. */
    public void recordMirror(boolean sent) {
        if (!mirror || !mirrorReported.compareAndSet(false, true)) {
            return;
        }
        String mirrorCluster = route.policy().mirror().clusterId() == null
                ? route.clusterId()
                : route.policy().mirror().clusterId();
        engine.metrics().mirrorDecision(route.id(), mirrorCluster, true, !sent);
        engine.mirrorRecorded(route);
    }

    @Override
    public void close() {
        if (!finished.compareAndSet(false, true) || permits == Permits.NONE) {
            return;
        }
        permits.cluster().releaseAborted();
        permits.route().releaseAborted();
        permits.global().releaseAborted();
        permits.breaker().abort();
        endpoint.onAbort();
        engine.metrics().requestFinished(route.id(), request.protocol(), 499,
                engine.nowNanos() - startNanos, null);
    }
}
