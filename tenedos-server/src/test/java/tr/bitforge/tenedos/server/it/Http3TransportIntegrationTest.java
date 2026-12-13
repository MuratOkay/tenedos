package tr.bitforge.tenedos.server.it;

import tr.bitforge.tenedos.server.TenedosApplication;
import tr.bitforge.tenedos.server.support.H3Client;
import tr.bitforge.tenedos.server.support.Ports;
import tr.bitforge.tenedos.server.support.StubBackend;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/** Proves the QUIC/HTTP/3 data plane end-to-end, including routing and response metadata. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = TenedosApplication.class)
class Http3TransportIntegrationTest {

    private static final StubBackend BACKEND = StubBackend.start("h3-1");
    private static final int H3_PORT = Ports.freeUdp();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("tenedos.http.enabled", () -> false);
        registry.add("tenedos.http3.enabled", () -> true);
        registry.add("tenedos.http3.port", () -> H3_PORT);
        registry.add("tenedos.grpc.enabled", () -> false);
        registry.add("tenedos.engine.health-check-interval-millis", () -> 60_000);
        registry.add("tenedos.clusters[0].id", () -> "h3-backend");
        registry.add("tenedos.clusters[0].limiter.algorithm", () -> "static");
        registry.add("tenedos.clusters[0].limiter.initial-limit", () -> 8);
        registry.add("tenedos.clusters[0].endpoints[0].id", () -> "h3-1");
        registry.add("tenedos.clusters[0].endpoints[0].uri", () -> BACKEND.baseUri().toString());
        registry.add("tenedos.routes[0].id", () -> "api");
        registry.add("tenedos.routes[0].path", () -> "/api");
        registry.add("tenedos.routes[0].cluster", () -> "h3-backend");
        registry.add("tenedos.routes[0].max-concurrency", () -> 32);
        registry.add("tenedos.routes[0].timeout-millis", () -> 3000);
        registry.add("tenedos.routes[0].retry-enabled", () -> false);
    }

    @Test
    void forwardsRequestsOverHttp3() throws Exception {
        try (H3Client client = H3Client.connect("127.0.0.1", H3_PORT)) {
            H3Client.Response response = client.get("/api/orders/1");

            assertThat(response.status()).isEqualTo(200);
            assertThat(response.body()).contains("h3-1");
            assertThat(response.headers()).containsEntry("x-tenedos-endpoint", "h3-1");
        }
    }

    @Test
    void routesUnknownPathsTo404OverHttp3() throws Exception {
        try (H3Client client = H3Client.connect("127.0.0.1", H3_PORT)) {
            H3Client.Response response = client.get("/unknown");

            assertThat(response.status()).isEqualTo(404);
        }
    }

    @AfterAll
    static void shutdown() {
        BACKEND.close();
    }
}
