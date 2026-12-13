package tr.bitforge.tenedos.server.admin;

import tr.bitforge.tenedos.core.breaker.CircuitBreaker;
import tr.bitforge.tenedos.core.cluster.Cluster;
import tr.bitforge.tenedos.core.cluster.ClusterSnapshot;
import tr.bitforge.tenedos.core.engine.AdaptiveEngine;
import tr.bitforge.tenedos.core.engine.EngineSnapshot;
import tr.bitforge.tenedos.core.engine.RouteSnapshot;
import tr.bitforge.tenedos.core.route.Route;
import tr.bitforge.tenedos.server.netty.MirrorDispatcher;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Live inspection and control of the data plane. */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private final AdaptiveEngine engine;
    private final MirrorDispatcher mirror;

    public AdminController(AdaptiveEngine engine, MirrorDispatcher mirror) {
        this.engine = engine;
        this.mirror = mirror;
    }

    @GetMapping("/state")
    public EngineSnapshot state() {
        return engine.snapshot();
    }

    @GetMapping("/routes")
    public List<RouteSnapshot> routes() {
        return engine.snapshot().routes();
    }

    @GetMapping("/clusters")
    public List<ClusterSnapshot> clusters() {
        return engine.snapshot().clusters();
    }

    @GetMapping("/mirror")
    public Map<String, Object> mirrorStatus() {
        Map<String, Object> routes = new LinkedHashMap<>();
        for (Route route : engine.routeTable().routes()) {
            routes.put(route.id(), Map.of(
                    "enabled", route.policy().mirror().enabled(),
                    "percentage", engine.mirrorPercentage(route.id()),
                    "targetCluster", route.policy().mirror().clusterId() == null
                            ? route.clusterId() : route.policy().mirror().clusterId()));
        }
        return Map.of("routes", routes, "sent", mirror.sent(), "dropped", mirror.dropped());
    }

    @PostMapping("/routes/{routeId}/mirror")
    public ResponseEntity<Map<String, Object>> setMirror(@PathVariable String routeId,
                                                         @RequestParam double percentage) {
        if (!engine.setMirrorPercentage(routeId, percentage)) {
            return ResponseEntity.badRequest().body(Map.of("error", "unknown route or invalid percentage"));
        }
        return ResponseEntity.ok(Map.of("route", routeId,
                "percentage", engine.mirrorPercentage(routeId)));
    }

    @PostMapping("/clusters/{clusterId}/limit")
    public ResponseEntity<Map<String, Object>> forceLimit(@PathVariable String clusterId,
                                                          @RequestParam int limit) {
        if (!engine.forceClusterLimit(clusterId, limit)) {
            return ResponseEntity.badRequest().body(Map.of("error", "unknown cluster or invalid limit"));
        }
        return ResponseEntity.ok(Map.of("cluster", clusterId, "limit", limit));
    }

    @PostMapping("/clusters/{clusterId}/breaker/{action}")
    public ResponseEntity<Map<String, Object>> breaker(@PathVariable String clusterId,
                                                       @PathVariable String action) {
        Cluster cluster = engine.cluster(clusterId);
        if (cluster == null) {
            return ResponseEntity.notFound().build();
        }
        CircuitBreaker breaker = cluster.breaker();
        switch (action) {
            case "open" -> breaker.forceOpen();
            case "close" -> breaker.forceClose();
            default -> {
                return ResponseEntity.badRequest().body(Map.of("error", "action must be open or close"));
            }
        }
        return ResponseEntity.ok(Map.of("cluster", clusterId, "circuit", breaker.state().name()));
    }

    @PostMapping("/clusters/{clusterId}/endpoints/{endpointId}/{action}")
    public ResponseEntity<Map<String, Object>> endpoint(@PathVariable String clusterId,
                                                        @PathVariable String endpointId,
                                                        @PathVariable String action) {
        Cluster cluster = engine.cluster(clusterId);
        if (cluster == null || cluster.endpoint(endpointId) == null) {
            return ResponseEntity.notFound().build();
        }
        boolean applied = switch (action) {
            case "eject" -> cluster.outlier().forceEject(endpointId);
            case "restore" -> cluster.outlier().forceRestore(endpointId);
            default -> false;
        };
        if (!applied) {
            return ResponseEntity.badRequest().body(Map.of("error", "action must be eject or restore"));
        }
        return ResponseEntity.ok(Map.of("cluster", clusterId, "endpoint", endpointId, "action", action));
    }
}
