package tr.bitforge.tenedos.core.cluster;

import tr.bitforge.tenedos.core.breaker.CircuitSnapshot;
import tr.bitforge.tenedos.core.limit.LimiterSnapshot;
import tr.bitforge.tenedos.core.outlier.HostHealth;

import java.util.List;

/** Cluster state exposed to the admin API. */
public record ClusterSnapshot(
        String id,
        String strategy,
        LimiterSnapshot limiter,
        CircuitSnapshot circuit,
        int ejectedHosts,
        List<EndpointSnapshot> endpoints) {

    public record EndpointSnapshot(
            String id,
            String uri,
            boolean healthy,
            int inFlight,
            double ewmaRttMillis,
            long requests,
            long failures,
            HostHealth outlier) {
    }
}
