package tr.bitforge.tenedos.core.outlier;

import tr.bitforge.tenedos.core.Clock;
import tr.bitforge.tenedos.core.FailureKind;
import tr.bitforge.tenedos.core.metrics.ProxyMetrics;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-cluster outlier detector.
 *
 * <p>Hosts are ejected after too many consecutive failures of a given class. Ejection duration
 * grows exponentially with each re-ejection ({@code base * ejectionCount}, capped). Two safety
 * valves prevent the detector from ejecting the whole fleet:</p>
 * <ul>
 *   <li>{@code maxEjectionPercent} caps the ejected share of the cluster.</li>
 *   <li>{@code healthyPanicThreshold} refuses any ejection that would push the selectable share
 *       below the panic threshold.</li>
 * </ul>
 * Once an ejection expires the host becomes a <em>probe</em>: it may serve at most
 * {@code maxProbeConcurrency} requests until it accumulates enough successes to be fully restored.
 */
public final class OutlierDetector {

    private final String clusterId;
    private final OutlierConfig config;
    private final Clock clock;
    private final ProxyMetrics metrics;
    private final Map<String, HostState> states = new ConcurrentHashMap<>();

    public OutlierDetector(String clusterId, OutlierConfig config, Clock clock, ProxyMetrics metrics,
                           List<String> endpointIds) {
        this.clusterId = clusterId;
        this.config = config;
        this.clock = clock;
        this.metrics = metrics;
        for (String id : endpointIds) {
            states.put(id, new HostState(id));
        }
    }

    public OutlierConfig config() {
        return config;
    }

    /** Should the host be considered for new traffic right now? */
    public boolean isSelectable(String endpointId, long nowNanos) {
        HostState state = states.get(endpointId);
        if (state == null) {
            return false;
        }
        maybeRecover(state, nowNanos);
        if (state.ejected) {
            return false;
        }
        return !state.probing || state.probeInFlight < config.maxProbeConcurrency();
    }

    /**
     * Reserves a probe slot (or a normal slot) for the endpoint. Selection is only advisory, so
     * this is the authoritative check that prevents unbounded traffic onto a probing host.
     */
    public boolean tryStartRequest(String endpointId, long nowNanos) {
        HostState state = states.get(endpointId);
        if (state == null) {
            return false;
        }
        synchronized (state) {
            maybeRecover(state, nowNanos);
            if (state.ejected) {
                return false;
            }
            if (state.probing) {
                if (state.probeInFlight >= config.maxProbeConcurrency()) {
                    return false;
                }
                state.probeInFlight++;
            }
            return true;
        }
    }

    public void recordSuccess(String endpointId) {
        HostState state = states.get(endpointId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            state.consecutive5xx = 0;
            state.consecutiveGateway = 0;
            state.consecutiveLocal = 0;
            if (state.probing) {
                state.probeInFlight = Math.max(0, state.probeInFlight - 1);
                state.successfulProbes++;
                if (state.successfulProbes >= config.successfulProbesToRecover()) {
                    state.probing = false;
                    state.ejectionCount = 0;
                    state.successfulProbes = 0;
                    metrics.endpointRecovered(clusterId, endpointId);
                }
            }
        }
    }

    public void recordFailure(String endpointId, FailureKind kind, int httpStatus) {
        if (kind == FailureKind.CLIENT_ERROR) {
            return;
        }
        HostState state = states.get(endpointId);
        if (state == null) {
            return;
        }
        long now = clock.nanoTime();
        synchronized (state) {
            if (state.probing) {
                state.probeInFlight = Math.max(0, state.probeInFlight - 1);
                state.probing = false;
                state.successfulProbes = 0;
                eject(state, now);
                return;
            }
            switch (kind) {
                case HTTP_5XX -> {
                    state.consecutive5xx++;
                    if (httpStatus == 502 || httpStatus == 503 || httpStatus == 504) {
                        state.consecutiveGateway++;
                    }
                }
                case CONNECT_FAILURE, TIMEOUT, PROTOCOL_ERROR -> state.consecutiveLocal++;
                case HTTP_429, CLIENT_ERROR -> {
                    // 429 signals load, not host failure: let the adaptive limiter handle it.
                }
            }
            if (state.consecutive5xx >= config.consecutive5xx()
                    || state.consecutiveGateway >= config.consecutiveGatewayFailures()
                    || state.consecutiveLocal >= config.consecutiveLocalOriginFailures()) {
                if (eject(state, now)) {
                    state.consecutive5xx = 0;
                    state.consecutiveGateway = 0;
                    state.consecutiveLocal = 0;
                }
            }
        }
    }

    /** Advances expired ejections into the probing phase. Cheap; call periodically. */
    public void sweep() {
        long now = clock.nanoTime();
        for (HostState state : states.values()) {
            synchronized (state) {
                maybeRecover(state, now);
            }
        }
    }

    private void maybeRecover(HostState state, long nowNanos) {
        if (state.ejected && nowNanos >= state.ejectedUntil) {
            state.ejected = false;
            state.probing = true;
            state.probeInFlight = 0;
            state.successfulProbes = 0;
        }
    }

    private boolean eject(HostState state, long nowNanos) {
        int total = states.size();
        if (total == 0) {
            return false;
        }
        int ejected = 0;
        int selectable = 0;
        for (HostState other : states.values()) {
            boolean otherEjected = other.ejected && nowNanos < other.ejectedUntil;
            if (otherEjected) {
                ejected++;
            } else {
                selectable++;
            }
        }
        if ((ejected + 1.0) / total > config.maxEjectionPercent()) {
            return false;
        }
        if ((selectable - 1.0) / total < config.healthyPanicThreshold()) {
            return false;
        }
        state.ejectionCount = Math.min(state.ejectionCount + 1, 64);
        long duration = Math.min(config.baseEjectionNanos() * state.ejectionCount, config.maxEjectionNanos());
        state.ejected = true;
        state.ejectedUntil = nowNanos + duration;
        state.ejections++;
        metrics.endpointEjected(clusterId, state.id, state.ejectionCount, duration / 1_000_000);
        return true;
    }

    public HostHealth health(String endpointId) {
        HostState state = states.get(endpointId);
        if (state == null) {
            return null;
        }
        synchronized (state) {
            return new HostHealth(endpointId, state.ejected, state.probing, state.ejectedUntil,
                    state.ejectionCount,
                    state.consecutive5xx + state.consecutiveGateway + state.consecutiveLocal,
                    state.ejections, state.probeInFlight);
        }
    }

    /** Forces a host out of rotation (used by the admin API). */
    public boolean forceEject(String endpointId) {
        HostState state = states.get(endpointId);
        if (state == null) {
            return false;
        }
        long now = clock.nanoTime();
        synchronized (state) {
            return eject(state, now);
        }
    }

    /** Clears all outlier state for a host (used by the admin API). */
    public boolean forceRestore(String endpointId) {
        HostState state = states.get(endpointId);
        if (state == null) {
            return false;
        }
        synchronized (state) {
            state.ejected = false;
            state.probing = false;
            state.probeInFlight = 0;
            state.successfulProbes = 0;
            state.ejectionCount = 0;
            state.consecutive5xx = 0;
            state.consecutiveGateway = 0;
            state.consecutiveLocal = 0;
        }
        metrics.endpointRecovered(clusterId, endpointId);
        return true;
    }

    public List<HostHealth> healthSnapshot() {
        List<HostHealth> snapshot = new ArrayList<>(states.size());
        for (String id : states.keySet()) {
            snapshot.add(health(id));
        }
        return snapshot;
    }

    private static final class HostState {

        private final String id;
        private volatile boolean ejected;
        private volatile boolean probing;
        private volatile long ejectedUntil;
        private int ejectionCount;
        private int consecutive5xx;
        private int consecutiveGateway;
        private int consecutiveLocal;
        private int successfulProbes;
        private int probeInFlight;
        private long ejections;

        private HostState(String id) {
            this.id = id;
        }
    }
}
