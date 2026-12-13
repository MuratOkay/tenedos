package tr.bitforge.tenedos.server.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;

/**
 * External configuration. Records + {@code @DefaultValue} keep the config surface compact while
 * still allowing every knob to be overridden from YAML, env vars or command line.
 */
@ConfigurationProperties(prefix = "tenedos")
public record ProxyProperties(
        @DefaultValue Http http,
        @DefaultValue Http3 http3,
        @DefaultValue Grpc grpc,
        @DefaultValue Tls tls,
        @DefaultValue Engine engine,
        @DefaultValue Upstream upstream,
        @DefaultValue List<Cluster> clusters,
        @DefaultValue List<Route> routes) {

    public ProxyProperties {
        http = http == null ? new Http(true, 8443, 16 * 1024 * 1024) : http;
        http3 = http3 == null ? new Http3(true, 8443, 30_000, 10_485_760, 4_194_304, 1024) : http3;
        grpc = grpc == null ? new Grpc(true, 9090, 4 * 1024 * 1024) : grpc;
        tls = tls == null ? new Tls("classpath:tls/dev-keystore.p12", "changeit", "tenedos") : tls;
        engine = engine == null ? new Engine(512, 0.5, 500, 5_000, 1_000) : engine;
        upstream = upstream == null ? new Upstream(1_000) : upstream;
        clusters = clusters == null ? List.of() : List.copyOf(clusters);
        routes = routes == null ? List.of() : List.copyOf(routes);
    }

    public record Http(@DefaultValue("true") boolean enabled,
                       @DefaultValue("8443") int port,
                       @DefaultValue("16777216") int maxBodyBytes) {
    }

    public record Http3(@DefaultValue("true") boolean enabled,
                        @DefaultValue("8443") int port,
                        @DefaultValue("30000") long maxIdleTimeoutMillis,
                        @DefaultValue("10485760") long initialMaxData,
                        @DefaultValue("4194304") long initialMaxStreamData,
                        @DefaultValue("1024") long initialMaxStreamsBidirectional) {
    }

    public record Grpc(@DefaultValue("true") boolean enabled,
                       @DefaultValue("9090") int port,
                       @DefaultValue("4194304") int maxInboundMessageBytes) {
    }

    public record Tls(@DefaultValue("classpath:tls/dev-keystore.p12") String keystore,
                      @DefaultValue("changeit") String password,
                      @DefaultValue("tenedos") String alias) {
    }

    public record Engine(@DefaultValue("512") int globalMaxConcurrency,
                         @DefaultValue("0.5") double globalLowPriorityFactor,
                         @DefaultValue("500") long maintenanceIntervalMillis,
                         @DefaultValue("5000") long healthCheckIntervalMillis,
                         @DefaultValue("1000") long healthCheckTimeoutMillis) {
    }

    public record Upstream(@DefaultValue("1000") long connectTimeoutMillis) {
    }

    public record Cluster(String id,
                          @DefaultValue("p2c") String strategy,
                          @DefaultValue Limiter limiter,
                          @DefaultValue Circuit circuit,
                          @DefaultValue Outlier outlier,
                          @DefaultValue List<Endpoint> endpoints) {

        public Cluster {
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("cluster id is required");
            }
            strategy = strategy == null ? "p2c" : strategy;
            limiter = limiter == null ? new Limiter("gradient2", 16, 8, 256, 0.9, 2.0, 0.95, 4, 1_000, 10_000, 0.9)
                    : limiter;
            circuit = circuit == null ? new Circuit(50, 20, 0.5, 5_000, 3, 3) : circuit;
            outlier = outlier == null ? new Outlier(5, 5, 3, 30_000, 300_000, 0.5, 0.5, 3, 1) : outlier;
            endpoints = endpoints == null ? List.of() : List.copyOf(endpoints);
            if (endpoints.isEmpty()) {
                throw new IllegalArgumentException("cluster " + id + " needs at least one endpoint");
            }
        }
    }

    public record Limiter(@DefaultValue("gradient2") String algorithm,
                          @DefaultValue("16") int initialLimit,
                          @DefaultValue("8") int minLimit,
                          @DefaultValue("256") int maxLimit,
                          @DefaultValue("0.9") double backoffRatio,
                          @DefaultValue("2.0") double congestionRatio,
                          @DefaultValue("0.95") double congestionBackoff,
                          @DefaultValue("4") int queueSize,
                          @DefaultValue("1000") long shortWindowMillis,
                          @DefaultValue("10000") long longWindowMillis,
                          @DefaultValue("0.9") double aimdDecrease) {
    }

    public record Circuit(@DefaultValue("50") int windowSize,
                          @DefaultValue("20") int minimumRequests,
                          @DefaultValue("0.5") double failureRateThreshold,
                          @DefaultValue("5000") long openMillis,
                          @DefaultValue("3") int halfOpenPermits,
                          @DefaultValue("3") int halfOpenSuccessesToClose) {
    }

    public record Outlier(@DefaultValue("5") int consecutive5xx,
                          @DefaultValue("5") int consecutiveGatewayFailures,
                          @DefaultValue("3") int consecutiveLocalOriginFailures,
                          @DefaultValue("30000") long baseEjectionMillis,
                          @DefaultValue("300000") long maxEjectionMillis,
                          @DefaultValue("0.5") double maxEjectionPercent,
                          @DefaultValue("0.5") double healthyPanicThreshold,
                          @DefaultValue("3") int successfulProbesToRecover,
                          @DefaultValue("1") int maxProbeConcurrency) {
    }

    public record Endpoint(String id,
                           String uri,
                           @DefaultValue("1.0") double weight,
                           @DefaultValue("/health") String healthPath) {

        public Endpoint {
            if (id == null || id.isBlank() || uri == null || uri.isBlank()) {
                throw new IllegalArgumentException("endpoint id and uri are required");
            }
            healthPath = healthPath == null || healthPath.isBlank() ? null : healthPath;
        }
    }

    public record Route(String id,
                        String host,
                        @DefaultValue("/") String path,
                        String cluster,
                        @DefaultValue("128") int maxConcurrency,
                        @DefaultValue("0.5") double lowPriorityFactor,
                        @DefaultValue("1.25") double highPriorityBonus,
                        @DefaultValue("5000") long timeoutMillis,
                        @DefaultValue("true") boolean retryEnabled,
                        @DefaultValue("2") int retryMaxAttempts,
                        @DefaultValue("0.2") double retryTokenRatio,
                        @DefaultValue("10") int retryMaxTokens,
                        @DefaultValue({"CONNECT_FAILURE", "TIMEOUT", "PROTOCOL_ERROR"}) List<String> retryOn,
                        @DefaultValue("false") boolean mirrorEnabled,
                        @DefaultValue("0") double mirrorPercentage,
                        String mirrorCluster,
                        @DefaultValue("x-tenedos-mirror") String mirrorHeader) {

        public Route {
            if (id == null || id.isBlank() || cluster == null || cluster.isBlank()) {
                throw new IllegalArgumentException("route id and cluster are required");
            }
            path = path == null || path.isBlank() ? "/" : path;
            retryOn = retryOn == null ? List.of("CONNECT_FAILURE", "TIMEOUT", "PROTOCOL_ERROR")
                    : List.copyOf(retryOn);
        }
    }
}
