package tr.bitforge.tenedos.demo;

import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCalls;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * gRPC echo service with a hand-written service definition (no protoc). Exposes a fast unary
 * method and a deliberately slow one so the proxy's gRPC admission and shedding can be exercised.
 */
@Component
public class DemoGrpcServer implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(DemoGrpcServer.class);

    private static final MethodDescriptor.Marshaller<String> STRING =
            new MethodDescriptor.Marshaller<>() {
                @Override
                public InputStream stream(String value) {
                    return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
                }

                @Override
                public String parse(InputStream stream) {
                    try {
                        return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                    } catch (IOException e) {
                        throw new IllegalArgumentException("cannot read message", e);
                    }
                }
            };

    private final int port;
    private final boolean enabled;
    private final String instance;
    private Server server;

    public DemoGrpcServer(@Value("${demo.grpc-port:9100}") int port,
                          @Value("${demo.grpc-enabled:true}") boolean enabled,
                          @Value("${demo.instance:backend}") String instance) {
        this.port = port;
        this.enabled = enabled;
        this.instance = instance;
    }

    @Override
    public synchronized void start() {
        if (!enabled || server != null) {
            return;
        }
        MethodDescriptor<String, String> echo = method("Echo");
        MethodDescriptor<String, String> slowEcho = method("SlowEcho");

        ServerServiceDefinition service = ServerServiceDefinition.builder("tenedos.demo.Echo")
                .addMethod(echo, ServerCalls.asyncUnaryCall((request, observer) -> {
                    observer.onNext(instance + ": " + request);
                    observer.onCompleted();
                }))
                .addMethod(slowEcho, ServerCalls.asyncUnaryCall((request, observer) -> {
                    try {
                        Thread.sleep(400);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    observer.onNext(instance + ": slow " + request);
                    observer.onCompleted();
                }))
                .build();
        try {
            server = NettyServerBuilder.forPort(port).addService(service).build().start();
            log.info("demo gRPC service tenedos.demo.Echo listening on 0.0.0.0:{} ({})", port, instance);
        } catch (IOException e) {
            throw new IllegalStateException("cannot start demo gRPC server on port " + port, e);
        }
    }

    private static MethodDescriptor<String, String> method(String name) {
        return MethodDescriptor.<String, String>newBuilder()
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName("tenedos.demo.Echo/" + name)
                .setRequestMarshaller(STRING)
                .setResponseMarshaller(STRING)
                .build();
    }

    @Override
    public synchronized void stop() {
        if (server != null) {
            server.shutdownNow();
            server = null;
        }
    }

    @Override
    public boolean isRunning() {
        return server != null;
    }

    @Override
    public int getPhase() {
        return 50;
    }
}
