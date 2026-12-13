package tr.bitforge.tenedos.server.netty;

import tr.bitforge.tenedos.core.Protocol;
import tr.bitforge.tenedos.server.config.ProxyProperties;
import tr.bitforge.tenedos.server.tls.TlsMaterial;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.incubator.codec.http3.Http3;
import io.netty.incubator.codec.http3.Http3FrameToHttpObjectCodec;
import io.netty.incubator.codec.http3.Http3ServerConnectionHandler;
import io.netty.incubator.codec.quic.InsecureQuicTokenHandler;
import io.netty.incubator.codec.quic.QuicChannel;
import io.netty.incubator.codec.quic.QuicSslContext;
import io.netty.incubator.codec.quic.QuicStreamChannel;
import io.netty.util.concurrent.DefaultThreadFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * QUIC/HTTP/3 frontend on UDP.
 *
 * <p>The incubator codec translates HTTP/3 frames into Netty {@code HttpObject}s via
 * {@link Http3FrameToHttpObjectCodec}, so the exact same {@link HttpProxyHandler} serves H3,
 * H2 and H1 — routing, shedding, retries and mirroring behave identically on every protocol.</p>
 */
@Component
public class Http3FrontendServer implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(Http3FrontendServer.class);

    private final ProxyProperties properties;
    private final TlsMaterial tls;
    private final HttpProxyHandlerFactory handlers;

    private EventLoopGroup group;
    private Channel datagramChannel;
    private volatile boolean running;

    public Http3FrontendServer(ProxyProperties properties, TlsMaterial tls,
                               HttpProxyHandlerFactory handlers) {
        this.properties = properties;
        this.tls = tls;
        this.handlers = handlers;
    }

    @Override
    public synchronized void start() {
        if (running || !properties.http3().enabled()) {
            return;
        }
        try {
            QuicSslContext sslContext = tls.quicServerContext();
            ChannelHandler codec = Http3.newQuicServerCodecBuilder()
                    .sslContext(sslContext)
                    .maxIdleTimeout(properties.http3().maxIdleTimeoutMillis(), TimeUnit.MILLISECONDS)
                    .initialMaxData(properties.http3().initialMaxData())
                    .initialMaxStreamDataBidirectionalLocal(properties.http3().initialMaxStreamData())
                    .initialMaxStreamDataBidirectionalRemote(properties.http3().initialMaxStreamData())
                    .initialMaxStreamsBidirectional(properties.http3().initialMaxStreamsBidirectional())
                    .tokenHandler(InsecureQuicTokenHandler.INSTANCE)
                    .handler(new ChannelInitializer<QuicChannel>() {
                        @Override
                        protected void initChannel(QuicChannel channel) {
                            channel.pipeline().addLast(new Http3ServerConnectionHandler(
                                    new ChannelInitializer<QuicStreamChannel>() {
                                        @Override
                                        protected void initChannel(QuicStreamChannel stream) {
                                            // The server connection handler already installed the H3 frame
                                            // codec and validators on this stream; only add the adapter.
                                            stream.pipeline().addLast(new Http3FrameToHttpObjectCodec(true));
                                            stream.pipeline().addLast(new HttpObjectAggregator(
                                                    properties.http().maxBodyBytes()));
                                            stream.pipeline().addLast(handlers.create(Protocol.HTTP_3));
                                        }
                                    }));
                        }
                    })
                    .build();

            group = new NioEventLoopGroup(0, new DefaultThreadFactory("tenedos-http3"));
            datagramChannel = new Bootstrap()
                    .group(group)
                    .channel(NioDatagramChannel.class)
                    .handler(codec)
                    .bind(properties.http3().port()).sync().channel();
            running = true;
            log.info("data plane (HTTP/3 over QUIC) listening on udp://0.0.0.0:{}",
                    properties.http3().port());
        } catch (Throwable e) {
            // The QUIC transport is native (BoringSSL). If it cannot load we keep the proxy
            // serving HTTP/1.1, HTTP/2 and gRPC instead of failing the whole process.
            log.error("HTTP/3 disabled: QUIC transport unavailable ({})", e.toString());
            stop();
        }
    }

    @Override
    public synchronized void stop() {
        running = false;
        if (datagramChannel != null) {
            datagramChannel.close();
            datagramChannel = null;
        }
        if (group != null) {
            group.shutdownGracefully(0, 5, TimeUnit.SECONDS);
            group = null;
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return 110;
    }
}
