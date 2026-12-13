package tr.bitforge.tenedos.server.observability;

import tr.bitforge.tenedos.core.cluster.Cluster;
import tr.bitforge.tenedos.core.cluster.ClusterSnapshot;
import tr.bitforge.tenedos.core.engine.AdaptiveEngine;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/** Cluster-level health: DOWN only when every configured cluster has zero selectable hosts. */
@Component
public class ProxyHealthIndicator implements HealthIndicator {

    private final AdaptiveEngine engine;

    public ProxyHealthIndicator(AdaptiveEngine engine) {
        this.engine = engine;
    }

    @Override
    public Health health() {
        Map<String, Object> details = new LinkedHashMap<>();
        boolean anyUsableCluster = false;
        for (Cluster cluster : engine.clusters()) {
            ClusterSnapshot snapshot = cluster.snapshot();
            long available = snapshot.endpoints().stream()
                    .filter(endpoint -> endpoint.healthy())
                    .filter(endpoint -> endpoint.outlier() == null || !endpoint.outlier().ejected())
                    .count();
            anyUsableCluster |= available > 0;
            details.put(cluster.id(), Map.of(
                    "availableHosts", available,
                    "totalHosts", snapshot.endpoints().size(),
                    "ejectedHosts", snapshot.ejectedHosts(),
                    "limit", snapshot.limiter().limit(),
                    "inFlight", snapshot.limiter().inFlight(),
                    "circuit", snapshot.circuit().state().name()));
        }
        Health.Builder builder = anyUsableCluster ? Health.up() : Health.down();
        return builder.withDetails(details).build();
    }
}
