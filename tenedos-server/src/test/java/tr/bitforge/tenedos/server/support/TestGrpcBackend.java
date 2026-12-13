package tr.bitforge.tenedos.server.support;

import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCalls;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/** In-process gRPC upstream with a fast and a deliberately slow unary method. */
public final class TestGrpcBackend implements AutoCloseable {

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
                        throw new IllegalArgumentException(e);
                    }
                }
            };

    private Server server;
    private final String name;
    private final AtomicInteger slowActive = new AtomicInteger();

    private TestGrpcBackend(String name) {
        this.name = name;
    }

    public static TestGrpcBackend start(String name) {
        TestGrpcBackend backend = new TestGrpcBackend(name);
        ServerServiceDefinition service = ServerServiceDefinition.builder("tenedos.demo.Echo")
                .addMethod(method("Echo"), ServerCalls.asyncUnaryCall((request, observer) -> {
                    observer.onNext(name + ": " + request);
                    observer.onCompleted();
                }))
                .addMethod(method("SlowEcho"), ServerCalls.asyncUnaryCall((request, observer) -> {
                    backend.slowActive.incrementAndGet();
                    try {
                        Thread.sleep(1_200);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        backend.slowActive.decrementAndGet();
                    }
                    observer.onNext(name + ": slow " + request);
                    observer.onCompleted();
                }))
                .build();
        try {
            backend.server = NettyServerBuilder.forPort(0).addService(service).build().start();
            return backend;
        } catch (IOException e) {
            throw new IllegalStateException("cannot start test gRPC backend", e);
        }
    }

    public static MethodDescriptor<String, String> method(String name) {
        return MethodDescriptor.<String, String>newBuilder()
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName("tenedos.demo.Echo/" + name)
                .setRequestMarshaller(STRING)
                .setResponseMarshaller(STRING)
                .build();
    }

    public int port() {
        return server.getPort();
    }

    public URI baseUri() {
        return URI.create("http://127.0.0.1:" + port());
    }

    public int activeSlowCalls() {
        return slowActive.get();
    }

    @Override
    public void close() {
        server.shutdownNow();
    }

    public String name() {
        return name;
    }
}
