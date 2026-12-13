package tr.bitforge.tenedos.server.it;

import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.StreamObserver;
import tr.bitforge.tenedos.server.TenedosApplication;
import tr.bitforge.tenedos.server.support.Ports;
import tr.bitforge.tenedos.server.support.TestGrpcBackend;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** End-to-end gRPC proxying: generic unary forwarding, status propagation and shedding. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = TenedosApplication.class)
class GrpcTransportIntegrationTest {

    private static final TestGrpcBackend BACKEND = TestGrpcBackend.start("grpc-1");
    private static final int GRPC_PORT = Ports.freeTcp();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("tenedos.http.enabled", () -> false);
        registry.add("tenedos.http3.enabled", () -> false);
        registry.add("tenedos.grpc.enabled", () -> true);
        registry.add("tenedos.grpc.port", () -> GRPC_PORT);
        registry.add("tenedos.engine.health-check-interval-millis", () -> 60_000);
        registry.add("tenedos.clusters[0].id", () -> "grpc-backend");
        registry.add("tenedos.clusters[0].limiter.algorithm", () -> "static");
        registry.add("tenedos.clusters[0].limiter.initial-limit", () -> 1);
        registry.add("tenedos.clusters[0].endpoints[0].id", () -> "grpc-1");
        registry.add("tenedos.clusters[0].endpoints[0].uri", () -> BACKEND.baseUri().toString());
        registry.add("tenedos.routes[0].id", () -> "grpc-echo");
        registry.add("tenedos.routes[0].path", () -> "/tenedos.demo.Echo");
        registry.add("tenedos.routes[0].cluster", () -> "grpc-backend");
        registry.add("tenedos.routes[0].max-concurrency", () -> 64);
        registry.add("tenedos.routes[0].timeout-millis", () -> 3000);
        registry.add("tenedos.routes[0].retry-enabled", () -> false);
    }

    private ManagedChannel channel() {
        return NettyChannelBuilder.forAddress("127.0.0.1", GRPC_PORT).usePlaintext().build();
    }

    @Test
    void forwardsUnaryCallsWithoutGeneratedStubs() throws Exception {
        ManagedChannel channel = channel();
        try {
            String response = ClientCalls.blockingUnaryCall(channel,
                    TestGrpcBackend.method("Echo"), CallOptions.DEFAULT, "hello");
            assertThat(response).isEqualTo("grpc-1: hello");
        } finally {
            channel.shutdownNow();
        }
    }

    @Test
    void propagatesUpstreamStatusCodes() throws Exception {
        ManagedChannel channel = channel();
        try {
            assertThatThrownBy(() -> ClientCalls.blockingUnaryCall(channel,
                    TestGrpcBackend.method("MissingMethod"), CallOptions.DEFAULT, "x"))
                    .isInstanceOf(StatusRuntimeException.class)
                    .satisfies(error -> assertThat(((StatusRuntimeException) error).getStatus().getCode())
                            .isEqualTo(Status.Code.UNIMPLEMENTED));
        } finally {
            channel.shutdownNow();
        }
    }

    @Test
    void shedsWithResourceExhaustedWhenTheLimitIsSaturated() throws Exception {
        ManagedChannel channel = channel();
        CompletableFuture<String> slow = new CompletableFuture<>();
        try {
            ClientCalls.asyncUnaryCall(channel.newCall(TestGrpcBackend.method("SlowEcho"), CallOptions.DEFAULT),
                    "hold-the-slot", new StreamObserver<>() {
                        @Override
                        public void onNext(String value) {
                            slow.complete(value);
                        }

                        @Override
                        public void onError(Throwable error) {
                            slow.completeExceptionally(error);
                        }

                        @Override
                        public void onCompleted() {
                        }
                    });
            await().atMost(Duration.ofSeconds(5)).until(() -> BACKEND.activeSlowCalls() == 1);

            assertThatThrownBy(() -> ClientCalls.blockingUnaryCall(channel,
                    TestGrpcBackend.method("Echo"), CallOptions.DEFAULT.withDeadlineAfter(2, TimeUnit.SECONDS),
                    "should-be-shed"))
                    .isInstanceOf(StatusRuntimeException.class)
                    .satisfies(error -> assertThat(((StatusRuntimeException) error).getStatus().getCode())
                            .isEqualTo(Status.Code.RESOURCE_EXHAUSTED));

            assertThat(slow.get(5, TimeUnit.SECONDS)).isEqualTo("grpc-1: slow hold-the-slot");
        } finally {
            channel.shutdownNow();
        }
    }

    @AfterAll
    static void shutdown() {
        BACKEND.close();
    }
}
