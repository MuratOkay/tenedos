package tr.bitforge.tenedos.server.grpc;

import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import tr.bitforge.tenedos.server.config.ProxyProperties;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Caches one HTTP/2 channel per upstream authority (gRPC channels are multiplexed and expensive). */
@Component
public class GrpcChannelPool {

    private final Map<String, ManagedChannel> channels = new ConcurrentHashMap<>();
    private final int maxInboundMessageBytes;

    public GrpcChannelPool(ProxyProperties properties) {
        this.maxInboundMessageBytes = properties.grpc().maxInboundMessageBytes();
    }

    public ManagedChannel channelFor(URI baseUri) {
        String key = baseUri.getScheme() + "://" + baseUri.getAuthority();
        return channels.computeIfAbsent(key, ignored -> {
            int port = baseUri.getPort() > 0 ? baseUri.getPort()
                    : ("https".equalsIgnoreCase(baseUri.getScheme()) ? 443 : 80);
            NettyChannelBuilder builder = NettyChannelBuilder.forAddress(baseUri.getHost(), port)
                    .maxInboundMessageSize(maxInboundMessageBytes)
                    .keepAliveTime(30, TimeUnit.SECONDS)
                    .keepAliveWithoutCalls(true);
            if ("https".equalsIgnoreCase(baseUri.getScheme())) {
                builder.useTransportSecurity();
            } else {
                builder.usePlaintext();
            }
            return builder.build();
        });
    }

    @PreDestroy
    void shutdown() {
        channels.values().forEach(channel -> {
            channel.shutdownNow();
            try {
                channel.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        channels.clear();
    }
}
