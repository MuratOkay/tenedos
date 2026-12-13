package tr.bitforge.tenedos.server.it;

import tr.bitforge.tenedos.server.TenedosApplication;
import tr.bitforge.tenedos.server.support.Ports;
import tr.bitforge.tenedos.server.support.StubBackend;
import tr.bitforge.tenedos.server.support.TestClients;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * End-to-end tests over real sockets: TLS + ALPN negotiation, HTTP/1.1 and HTTP/2 proxying,
 * header/body relay, adaptive shedding, retry exclusion and live mirroring.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = TenedosApplication.class)
class HttpTransportIntegrationTest {

    private static final StubBackend BACKEND = StubBackend.start("orders-1");
    private static final StubBackend SHADOW = StubBackend.start("shadow-1");
    private static final int HTTP_PORT = Ports.freeTcp();
    private static final ObjectMapper JSON = new ObjectMapper();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("tenedos.http.enabled", () -> true);
        registry.add("tenedos.http.port", () -> HTTP_PORT);
        registry.add("tenedos.http3.enabled", () -> false);
        registry.add("tenedos.grpc.enabled", () -> false);
        registry.add("tenedos.engine.health-check-interval-millis", () -> 60_000);
        registry.add("tenedos.engine.health-check-timeout-millis", () -> 500);

        registry.add("tenedos.clusters[0].id", () -> "backend");
        registry.add("tenedos.clusters[0].limiter.algorithm", () -> "static");
        registry.add("tenedos.clusters[0].limiter.initial-limit", () -> 8);
        registry.add("tenedos.clusters[0].endpoints[0].id", () -> "backend-1");
        registry.add("tenedos.clusters[0].endpoints[0].uri", () -> BACKEND.baseUri().toString());
        registry.add("tenedos.clusters[0].endpoints[0].health-path", () -> "/health");

        registry.add("tenedos.clusters[1].id", () -> "slow");
        registry.add("tenedos.clusters[1].limiter.algorithm", () -> "gradient2");
        registry.add("tenedos.clusters[1].limiter.initial-limit", () -> 2);
        registry.add("tenedos.clusters[1].limiter.min-limit", () -> 1);
        registry.add("tenedos.clusters[1].limiter.max-limit", () -> 4);
        registry.add("tenedos.clusters[1].endpoints[0].id", () -> "slow-1");
        registry.add("tenedos.clusters[1].endpoints[0].uri", () -> BACKEND.baseUri().toString());

        registry.add("tenedos.clusters[2].id", () -> "flaky");
        registry.add("tenedos.clusters[2].limiter.algorithm", () -> "static");
        registry.add("tenedos.clusters[2].limiter.initial-limit", () -> 8);
        registry.add("tenedos.clusters[2].endpoints[0].id", () -> "flaky-1");
        registry.add("tenedos.clusters[2].endpoints[0].uri", () -> BACKEND.baseUri().toString());

        registry.add("tenedos.clusters[3].id", () -> "shadow");
        registry.add("tenedos.clusters[3].limiter.algorithm", () -> "static");
        registry.add("tenedos.clusters[3].limiter.initial-limit", () -> 16);
        registry.add("tenedos.clusters[3].endpoints[0].id", () -> "shadow-1");
        registry.add("tenedos.clusters[3].endpoints[0].uri", () -> SHADOW.baseUri().toString());
        registry.add("tenedos.clusters[3].endpoints[0].health-path", () -> "/health");

        registry.add("tenedos.routes[0].id", () -> "api");
        registry.add("tenedos.routes[0].path", () -> "/api");
        registry.add("tenedos.routes[0].cluster", () -> "backend");
        registry.add("tenedos.routes[0].max-concurrency", () -> 64);
        registry.add("tenedos.routes[0].timeout-millis", () -> 3000);
        registry.add("tenedos.routes[0].retry-enabled", () -> false);
        registry.add("tenedos.routes[0].mirror-enabled", () -> true);
        registry.add("tenedos.routes[0].mirror-percentage", () -> 100);
        registry.add("tenedos.routes[0].mirror-cluster", () -> "shadow");

        registry.add("tenedos.routes[1].id", () -> "slow");
        registry.add("tenedos.routes[1].path", () -> "/slow");
        registry.add("tenedos.routes[1].cluster", () -> "slow");
        registry.add("tenedos.routes[1].max-concurrency", () -> 32);
        registry.add("tenedos.routes[1].timeout-millis", () -> 5000);
        registry.add("tenedos.routes[1].retry-enabled", () -> false);

        registry.add("tenedos.routes[2].id", () -> "flaky");
        registry.add("tenedos.routes[2].path", () -> "/failing");
        registry.add("tenedos.routes[2].cluster", () -> "flaky");
        registry.add("tenedos.routes[2].max-concurrency", () -> 8);
        registry.add("tenedos.routes[2].timeout-millis", () -> 3000);
        registry.add("tenedos.routes[2].retry-enabled", () -> true);
        registry.add("tenedos.routes[2].retry-max-attempts", () -> 2);
        registry.add("tenedos.routes[2].retry-on[0]", () -> "HTTP_5XX");
    }

    @Value("${local.server.port}")
    private int adminPort;

    private URI proxy(String path) {
        return URI.create("https://localhost:" + HTTP_PORT + path);
    }

    private URI admin(String path) {
        return URI.create("http://localhost:" + adminPort + path);
    }

    @Test
    void forwardsHttp11WithMetadata() throws Exception {
        HttpResponse<String> response = TestClients.http11().send(
                TestClients.get(proxy("/api/orders/1")), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.version()).isEqualTo(HttpClient.Version.HTTP_1_1);
        assertThat(response.body()).contains("orders-1").contains("\"path\":\"/api/orders/1\"");
        assertThat(response.headers().firstValue("x-tenedos-endpoint")).hasValue("backend-1");
        assertThat(response.headers().firstValue("x-tenedos-attempt")).hasValue("1");
        assertThat(response.headers().firstValue("alt-svc")).isEmpty(); // H3 disabled in this context
    }

    @Test
    void forwardsHttp2OverAlpn() throws Exception {
        HttpResponse<String> response = TestClients.http2().send(
                TestClients.get(proxy("/api/orders/42")), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.version()).isEqualTo(HttpClient.Version.HTTP_2);
        assertThat(response.body()).contains("orders-1");
    }

    @Test
    void forwardsRequestBodies() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(proxy("/api/orders"))
                .timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.ofString("hello proxy"))
                .build();

        HttpResponse<String> response = TestClients.http11().send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"method\":\"POST\"").contains("\"bodyBytes\":11");
    }

    @Test
    void returns404ForUnmatchedRoutes() throws Exception {
        HttpResponse<String> response = TestClients.http11().send(
                TestClients.get(proxy("/nope")), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(404);
    }

    @Test
    void mirrorsSampledTrafficToTheShadowCluster() throws Exception {
        long before = SHADOW.shadowRequests();
        HttpResponse<String> response = TestClients.http11().send(
                TestClients.get(proxy("/api/orders/7")), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);

        await().atMost(Duration.ofSeconds(5))
                .until(() -> SHADOW.shadowRequests() > before);

        JsonNode state = JSON.readTree(adminGet("/admin/state").body());
        assertThat(findRoute(state, "api").path("mirrored").asLong()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void shedsWhenTheAdaptiveClusterLimitIsSaturated() throws Exception {
        HttpClient client = TestClients.http2();
        List<CompletableFuture<HttpResponse<String>>> futures = IntStream.range(0, 6)
                .mapToObj(i -> client.sendAsync(
                        TestClients.get(proxy("/slow/api/slow?delayMs=800")),
                        HttpResponse.BodyHandlers.ofString()))
                .toList();
        List<HttpResponse<String>> responses = new ArrayList<>();
        for (CompletableFuture<HttpResponse<String>> future : futures) {
            responses.add(future.get(15, TimeUnit.SECONDS));
        }

        long succeeded = responses.stream().filter(r -> r.statusCode() == 200).count();
        List<HttpResponse<String>> shed = responses.stream()
                .filter(r -> r.statusCode() == 503)
                .toList();

        assertThat(succeeded).isGreaterThanOrEqualTo(1);
        assertThat(shed).isNotEmpty();
        assertThat(shed).allSatisfy(response -> {
            assertThat(response.headers().firstValue("x-tenedos-shed")).hasValue("cluster_concurrency");
            assertThat(response.headers().firstValue("retry-after")).hasValue("1");
        });
    }

    @Test
    void retriesServerErrorsAndExcludesTheFailedHost() throws Exception {
        HttpResponse<String> response = TestClients.http11().send(
                TestClients.get(proxy("/failing/api/orders/1")), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.headers().firstValue("x-tenedos-shed")).hasValue("no_healthy_endpoints");

        JsonNode state = JSON.readTree(adminGet("/admin/state").body());
        assertThat(findRoute(state, "flaky").path("retries").asLong()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void circuitBreakerCanBeForcedOpenViaTheAdminApi() throws Exception {
        adminPost("/admin/clusters/slow/breaker/open");
        try {
            HttpResponse<String> response = TestClients.http11().send(
                    TestClients.get(proxy("/slow/api/slow?delayMs=1")), HttpResponse.BodyHandlers.ofString());

            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.headers().firstValue("x-tenedos-shed")).hasValue("circuit_open");
        } finally {
            adminPost("/admin/clusters/slow/breaker/close");
        }
    }

    @Test
    void exposesPrometheusMetrics() throws Exception {
        TestClients.http11().send(TestClients.get(proxy("/api/orders/9")),
                HttpResponse.BodyHandlers.ofString());

        HttpResponse<String> metrics = TestClients.plain().send(
                HttpRequest.newBuilder(admin("/actuator/prometheus")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(metrics.statusCode()).isEqualTo(200);
        assertThat(metrics.body()).contains("tenedos_requests_total").contains("tenedos_cluster_limit");
    }

    private HttpResponse<String> adminGet(String path) throws Exception {
        return TestClients.plain().send(HttpRequest.newBuilder(admin(path))
                .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> adminPost(String path) throws Exception {
        return TestClients.plain().send(HttpRequest.newBuilder(admin(path))
                .timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode findRoute(JsonNode state, String routeId) {
        for (JsonNode route : state.path("routes")) {
            if (route.path("id").asString().equals(routeId)) {
                return route;
            }
        }
        throw new AssertionError("route not found: " + routeId);
    }

    @AfterAll
    static void shutdownStubs() {
        BACKEND.close();
        SHADOW.close();
    }
}
