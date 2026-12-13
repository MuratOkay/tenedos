package tr.bitforge.tenedos.core.cluster;

import tr.bitforge.tenedos.core.Clock;
import tr.bitforge.tenedos.core.breaker.CircuitBreaker;
import tr.bitforge.tenedos.core.limit.ConcurrencyLimiter;
import tr.bitforge.tenedos.core.outlier.HostHealth;
import tr.bitforge.tenedos.core.outlier.OutlierDetector;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * A set of upstream hosts plus the three feedback loops that protect them:
 * the adaptive {@link ConcurrencyLimiter}, the {@link CircuitBreaker} and the
 * {@link OutlierDetector}.
 */
public final class Cluster {

    private final String id;
    private final List<Endpoint> endpoints;
    private final LoadBalancer loadBalancer;
    private final ConcurrencyLimiter limiter;
    private final CircuitBreaker breaker;
    private final OutlierDetector outlier;
    private final Clock clock;

    public Cluster(String id, List<Endpoint> endpoints, LoadBalancer loadBalancer,
                   ConcurrencyLimiter limiter, CircuitBreaker breaker, OutlierDetector outlier,
                   Clock clock) {
        this.id = id;
        this.endpoints = List.copyOf(endpoints);
        this.loadBalancer = loadBalancer;
        this.limiter = limiter;
        this.breaker = breaker;
        this.outlier = outlier;
        this.clock = clock;
        if (this.endpoints.isEmpty()) {
            throw new IllegalArgumentException("cluster " + id + " needs at least one endpoint");
        }
    }

    /**
     * Picks a host and atomically books an in-flight slot on it.
     *
     * @return the chosen endpoint, or {@code null} if every host is ejected/probing.
     */
    public Endpoint pick(Random random) {
        return pick(random, java.util.Set.of());
    }

    /** Like {@link #pick(Random)} but never returns an endpoint in {@code excludedIds} (retries). */
    public Endpoint pick(Random random, java.util.Set<String> excludedIds) {
        long now = clock.nanoTime();
        List<Endpoint> candidates = selectable(now, excludedIds);
        while (!candidates.isEmpty()) {
            Endpoint candidate = loadBalancer.pick(candidates, random);
            if (candidate == null) {
                return null;
            }
            if (outlier.tryStartRequest(candidate.id(), now)) {
                candidate.onRequestStart();
                return candidate;
            }
            candidates.remove(candidate);
        }
        return null;
    }

    /** Side-effect-free selection used for shadow traffic (no in-flight accounting). */
    public Endpoint preview(Random random) {
        List<Endpoint> candidates = selectable(clock.nanoTime(), java.util.Set.of());
        return candidates.isEmpty() ? null : loadBalancer.pick(candidates, random);
    }

    private List<Endpoint> selectable(long now, java.util.Set<String> excludedIds) {
        List<Endpoint> candidates = new ArrayList<>(endpoints.size());
        for (Endpoint endpoint : endpoints) {
            if (excludedIds.contains(endpoint.id())) {
                continue;
            }
            if (endpoint.healthy() && outlier.isSelectable(endpoint.id(), now)) {
                candidates.add(endpoint);
            }
        }
        if (candidates.isEmpty()) {
            // Panic mode: all active health checks are failing, so ignore the health flag but
            // still respect outlier ejections (an ejected host is known-bad, not merely unknown).
            for (Endpoint endpoint : endpoints) {
                if (!excludedIds.contains(endpoint.id()) && outlier.isSelectable(endpoint.id(), now)) {
                    candidates.add(endpoint);
                }
            }
        }
        return candidates;
    }

    public String id() {
        return id;
    }

    public List<Endpoint> endpoints() {
        return endpoints;
    }

    public ConcurrencyLimiter limiter() {
        return limiter;
    }

    public CircuitBreaker breaker() {
        return breaker;
    }

    public OutlierDetector outlier() {
        return outlier;
    }

    public LoadBalancer loadBalancer() {
        return loadBalancer;
    }

    public Endpoint endpoint(String endpointId) {
        for (Endpoint endpoint : endpoints) {
            if (endpoint.id().equals(endpointId)) {
                return endpoint;
            }
        }
        return null;
    }

    public ClusterSnapshot snapshot() {
        List<ClusterSnapshot.EndpointSnapshot> endpointSnapshots = new ArrayList<>(endpoints.size());
        int ejected = 0;
        for (Endpoint endpoint : endpoints) {
            HostHealth health = outlier.health(endpoint.id());
            if (health != null && health.ejected()) {
                ejected++;
            }
            endpointSnapshots.add(new ClusterSnapshot.EndpointSnapshot(
                    endpoint.id(),
                    endpoint.baseUri().toString(),
                    endpoint.healthy(),
                    endpoint.inFlight(),
                    Math.round(endpoint.ewmaRttNanos() / 10_000.0) / 100.0,
                    endpoint.requests(),
                    endpoint.failures(),
                    health));
        }
        return new ClusterSnapshot(id, loadBalancer.strategy(), limiter.snapshot(),
                breaker.snapshot(), ejected, List.copyOf(endpointSnapshots));
    }
}
