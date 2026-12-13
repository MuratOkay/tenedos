package tr.bitforge.tenedos.server.grpc;

import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import tr.bitforge.tenedos.core.engine.AdaptiveEngine;
import tr.bitforge.tenedos.server.config.ProxyProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * gRPC ingress. grpc-java owns flow control, framing and trailers; our generic call handler only
 * decides admission and forwards raw messages, so unary and all three streaming shapes work.
 */
@Component
public class GrpcProxyServer implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(GrpcProxyServer.class);

    private final ProxyProperties properties;
    private final AdaptiveEngine engine;
    private final GrpcChannelPool channelPool;

    private Server server;
    private volatile boolean running;

    public GrpcProxyServer(ProxyProperties properties, AdaptiveEngine engine, GrpcChannelPool channelPool) {
        this.properties = properties;
        this.engine = engine;
        this.channelPool = channelPool;
    }

    @Override
    public synchronized void start() {
        if (running || !properties.grpc().enabled()) {
            return;
        }
        try {
            server = NettyServerBuilder.forPort(properties.grpc().port())
                    .fallbackHandlerRegistry(new GrpcProxyHandlerRegistry(engine, channelPool))
                    .maxInboundMessageSize(properties.grpc().maxInboundMessageBytes())
                    .build()
                    .start();
            running = true;
            log.info("data plane (gRPC, h2c) listening on 0.0.0.0:{}", properties.grpc().port());
        } catch (Exception e) {
            throw new IllegalStateException("cannot start gRPC frontend on port "
                    + properties.grpc().port(), e);
        }
    }

    @Override
    public synchronized void stop() {
        running = false;
        if (server != null) {
            server.shutdownNow();
            try {
                server.awaitTermination(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            server = null;
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return 120;
    }
}
