package tr.bitforge.tenedos.core.engine;

import tr.bitforge.tenedos.core.cluster.ClusterSnapshot;
import tr.bitforge.tenedos.core.limit.LimiterSnapshot;

import java.util.List;

/** Whole-proxy state exposed by the admin API and the demo dashboard. */
public record EngineSnapshot(
        long timestampMillis,
        LimiterSnapshot globalLimiter,
        List<RouteSnapshot> routes,
        List<ClusterSnapshot> clusters) {
}
