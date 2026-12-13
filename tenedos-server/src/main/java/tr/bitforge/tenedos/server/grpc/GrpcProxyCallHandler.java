package tr.bitforge.tenedos.server.grpc;

import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import tr.bitforge.tenedos.core.FailureKind;
import tr.bitforge.tenedos.core.Priority;
import tr.bitforge.tenedos.core.ShedReason;
import tr.bitforge.tenedos.core.engine.AdaptiveEngine;
import tr.bitforge.tenedos.core.engine.Attempt;
import tr.bitforge.tenedos.core.engine.ProxyRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Generic gRPC proxy call. The downstream {@link ServerCall} and upstream {@link ClientCall} are
 * bridged message-by-message with flow control, metadata and deadline propagation, and the attempt
 * outcome is reported back to the adaptive engine when the upstream closes.
 */
final class GrpcProxyCallHandler implements ServerCallHandler<InputStream, InputStream> {

    private static final Logger log = LoggerFactory.getLogger(GrpcProxyCallHandler.class);

    private final AdaptiveEngine engine;
    private final GrpcChannelPool channelPool;
    private final String authority;

    GrpcProxyCallHandler(AdaptiveEngine engine, GrpcChannelPool channelPool, String authority) {
        this.engine = engine;
        this.channelPool = channelPool;
        this.authority = authority;
    }

    @Override
    public ServerCall.Listener<InputStream> startCall(ServerCall<InputStream, InputStream> call,
                                                      Metadata headers) {
        String fullMethod = call.getMethodDescriptor().getFullMethodName();
        Priority priority = Priority.fromHeader(ascii(headers, "x-tenedos-priority"));
        String requestId = ascii(headers, "x-request-id");
        if (requestId == null || requestId.isBlank()) {
            requestId = UUID.randomUUID().toString();
        }
        ProxyRequest proxyRequest = ProxyRequest.grpc(
                authority == null || authority.isBlank() ? "localhost" : authority,
                "/" + fullMethod, priority, requestId);

        Attempt attempt = engine.begin(proxyRequest);
        log.debug("gRPC startCall {} authority={} attempt={} kind={}", fullMethod, authority,
                attempt.attemptNumber(), attempt.kind());
        if (attempt.noRoute()) {
            attempt.close();
            call.close(Status.UNIMPLEMENTED.withDescription("no route for /" + fullMethod), new Metadata());
            return new ServerCall.Listener<>() {
            };
        }
        if (attempt.shed()) {
            call.close(shedStatus(attempt.shedReason())
                    .withDescription(attempt.shedReason().description()), new Metadata());
            return new ServerCall.Listener<>() {
            };
        }

        ManagedChannel channel = channelPool.channelFor(attempt.endpoint().baseUri());
        Duration timeout = Duration.ofMillis(attempt.route().policy().requestTimeoutMillis());
        ClientCall<InputStream, InputStream> upstream = channel.newCall(
                GrpcDescriptors.dynamic(fullMethod),
                CallOptions.DEFAULT.withDeadline(deadline(headers, timeout)));

        long startedAt = System.nanoTime();
        AtomicBoolean paused = new AtomicBoolean();
        call.sendHeaders(new Metadata());

        upstream.start(new ClientCall.Listener<>() {
            @Override
            public void onMessage(InputStream message) {
                if (!call.isCancelled()) {
                    call.sendMessage(buffer(message));
                }
                upstream.request(1);
            }

            @Override
            public void onClose(Status status, Metadata trailers) {
                log.debug("upstream closed: {}", status);
                record(attempt, status, System.nanoTime() - startedAt);
                if (!call.isCancelled()) {
                    call.close(status, trailers == null ? new Metadata() : trailers);
                }
            }

            @Override
            public void onReady() {
                if (paused.getAndSet(false)) {
                    call.request(1);
                }
            }
        }, forwardMetadata(headers));
        upstream.request(1);
        call.request(1);

        return new ServerCall.Listener<>() {
            @Override
            public void onMessage(InputStream message) {
                log.debug("downstream -> upstream message");
                upstream.sendMessage(buffer(message));
                if (upstream.isReady()) {
                    call.request(1);
                } else {
                    paused.set(true);
                }
            }

            @Override
            public void onHalfClose() {
                log.debug("downstream half-close");
                upstream.halfClose();
            }

            @Override
            public void onCancel() {
                upstream.cancel("downstream cancelled", null);
                attempt.close();
            }
        };
    }

    /**
     * gRPC only guarantees that a message stream is valid for the duration of the callback, so a
     * proxy must copy the bytes before handing the message to the other call.
     */
    private static ByteArrayInputStream buffer(InputStream message) {
        try {
            return new ByteArrayInputStream(message.readAllBytes());
        } catch (IOException e) {
            throw Status.INTERNAL.withDescription("cannot read gRPC message")
                    .withCause(e).asRuntimeException();
        }
    }

    private static void record(Attempt attempt, Status status, long rttNanos) {
        switch (status.getCode()) {
            case OK -> attempt.complete(200, rttNanos);
            case UNAVAILABLE -> attempt.fail(FailureKind.CONNECT_FAILURE, rttNanos);
            case DEADLINE_EXCEEDED -> attempt.fail(FailureKind.TIMEOUT, rttNanos);
            case RESOURCE_EXHAUSTED -> attempt.complete(429, rttNanos);
            case CANCELLED -> attempt.close();
            // Client-side gRPC errors must not eject a host or trip the breaker.
            case INVALID_ARGUMENT, NOT_FOUND, ALREADY_EXISTS, PERMISSION_DENIED, UNAUTHENTICATED,
                 FAILED_PRECONDITION, OUT_OF_RANGE, UNIMPLEMENTED -> attempt.complete(400, rttNanos);
            default -> attempt.complete(500, rttNanos);
        }
    }

    private static Status shedStatus(ShedReason reason) {
        return switch (reason) {
            case CIRCUIT_OPEN, NO_HEALTHY_ENDPOINTS -> Status.UNAVAILABLE;
            case NO_CLUSTER -> Status.INTERNAL;
            default -> Status.RESOURCE_EXHAUSTED;
        };
    }

    private static String ascii(Metadata headers, String key) {
        return headers.get(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER));
    }

    private static Metadata forwardMetadata(Metadata source) {
        Metadata copy = new Metadata();
        for (String key : source.keys()) {
            if (key.equals("grpc-timeout") || key.startsWith(":")) {
                continue;
            }
            if (key.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
                Metadata.Key<byte[]> binaryKey = Metadata.Key.of(key, Metadata.BINARY_BYTE_MARSHALLER);
                Iterable<byte[]> values = source.getAll(binaryKey);
                if (values != null) {
                    values.forEach(value -> copy.put(binaryKey, value));
                }
            } else {
                Metadata.Key<String> asciiKey = Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER);
                Iterable<String> values = source.getAll(asciiKey);
                if (values != null) {
                    values.forEach(value -> copy.put(asciiKey, value));
                }
            }
        }
        return copy;
    }

    private static Deadline deadline(Metadata headers, Duration fallback) {
        Duration requested = parseTimeout(ascii(headers, "grpc-timeout"));
        Duration effective = requested == null || requested.compareTo(fallback) > 0 ? fallback : requested;
        return Deadline.after(effective.toNanos(), TimeUnit.NANOSECONDS);
    }

    static Duration parseTimeout(String raw) {
        if (raw == null || raw.length() < 2) {
            return null;
        }
        char unit = raw.charAt(raw.length() - 1);
        long amount;
        try {
            amount = Long.parseLong(raw.substring(0, raw.length() - 1));
        } catch (NumberFormatException e) {
            return null;
        }
        if (amount <= 0) {
            return null;
        }
        return switch (unit) {
            case 'n' -> Duration.ofNanos(amount);
            case 'u' -> Duration.ofNanos(amount * 1_000);
            case 'm' -> Duration.ofMillis(amount);
            case 'S' -> Duration.ofSeconds(amount);
            case 'M' -> Duration.ofMinutes(amount);
            case 'H' -> Duration.ofHours(amount);
            default -> null;
        };
    }
}
