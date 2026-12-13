package tr.bitforge.tenedos.server.admin;

import tr.bitforge.tenedos.core.FailureKind;
import tr.bitforge.tenedos.core.cluster.Cluster;
import tr.bitforge.tenedos.core.cluster.Endpoint;
import tr.bitforge.tenedos.core.engine.AdaptiveEngine;
import tr.bitforge.tenedos.core.outlier.HostHealth;
import tr.bitforge.tenedos.server.config.ProxyProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Active health checking (the passive side is outlier detection). Endpoints with a configured
 * {@code health-path} are probed in parallel; the cluster's selection logic ignores unhealthy hosts
 * unless every host is unhealthy (panic mode).
 */
@Component
public class ActiveHealthChecker {

    private static final Logger log = LoggerFactory.getLogger(ActiveHealthChecker.class);

    private final AdaptiveEngine engine;
    private final HttpClient client;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, String> healthPaths = new HashMap<>();
    private final Duration timeout;

    public ActiveHealthChecker(AdaptiveEngine engine, ProxyProperties properties) {
        this.engine = engine;
        this.timeout = Duration.ofMillis(properties.engine().healthCheckTimeoutMillis());
        for (ProxyProperties.Cluster cluster : properties.clusters()) {
            for (ProxyProperties.Endpoint endpoint : cluster.endpoints()) {
                if (endpoint.healthPath() != null) {
                    healthPaths.put(cluster.id() + "|" + endpoint.id(), endpoint.healthPath());
                }
            }
        }
        this.client = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .executor(executor)
                .build();
    }

    public void checkAll() {
        List<CompletableFuture<?>> checks = new ArrayList<>();
        for (Cluster cluster : engine.clusters()) {
            for (Endpoint endpoint : cluster.endpoints()) {
                String path = healthPaths.get(cluster.id() + "|" + endpoint.id());
                if (path != null) {
                    checks.add(check(cluster, endpoint, path));
                }
            }
        }
        if (checks.isEmpty()) {
            return;
        }
        CompletableFuture.allOf(checks.toArray(CompletableFuture[]::new))
                .orTimeout(Math.max(1, timeout.toMillis()) * 2, java.util.concurrent.TimeUnit.MILLISECONDS)
                .exceptionally(error -> null)
                .join();
    }

    private CompletableFuture<Void> check(Cluster cluster, Endpoint endpoint, String path) {
        URI uri = endpoint.resolve(path);
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(timeout).GET().build();
        return client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                .handle((response, error) -> {
                    boolean healthy = error == null
                            && response.statusCode() >= 200 && response.statusCode() < 400;
                    if (endpoint.healthy() != healthy) {
                        endpoint.setHealthy(healthy);
                        log.info("endpoint {} health -> {} ({})", endpoint.id(),
                                healthy ? "UP" : "DOWN", healthy ? uri : error);
                    }
                    // A probing (recently ejected) host is only selected occasionally, so the active
                    // check doubles as its probe and drives the recovery state machine.
                    HostHealth state = cluster.outlier().health(endpoint.id());
                    if (state != null && state.probing()) {
                        if (healthy) {
                            cluster.outlier().recordSuccess(endpoint.id());
                        } else {
                            cluster.outlier().recordFailure(endpoint.id(), FailureKind.CONNECT_FAILURE, 0);
                        }
                    }
                    return null;
                });
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
