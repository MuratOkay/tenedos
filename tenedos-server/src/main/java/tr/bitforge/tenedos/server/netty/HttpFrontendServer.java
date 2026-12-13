package tr.bitforge.tenedos.server.netty;

import tr.bitforge.tenedos.core.Protocol;
import tr.bitforge.tenedos.server.config.ProxyProperties;
import tr.bitforge.tenedos.server.tls.TlsMaterial;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.util.concurrent.DefaultThreadFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * TLS + ALPN frontend: one port serves HTTP/2 ({@code h2}) and HTTP/1.1 ({@code http/1.1}).
 * Every stream/connection gets its own proxy handler instance.
 */
@Component
public class HttpFrontendServer implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(HttpFrontendServer.class);

    private final ProxyProperties properties;
    private final TlsMaterial tls;
    private final HttpProxyHandlerFactory handlers;

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;
    private volatile boolean running;

    public HttpFrontendServer(ProxyProperties properties, TlsMaterial tls,
                              HttpProxyHandlerFactory handlers) {
        this.properties = properties;
        this.tls = tls;
        this.handlers = handlers;
    }

    @Override
    public synchronized void start() {
        if (running || !properties.http().enabled()) {
            return;
        }
        try {
            SslContext sslContext = tls.tlsServerContext();
            bossGroup = new NioEventLoopGroup(1, new DefaultThreadFactory("tenedos-http-boss"));
            workerGroup = new NioEventLoopGroup(0, new DefaultThreadFactory("tenedos-http-worker"));
            ServerBootstrap bootstrap = new ServerBootstrap()
                    .group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .option(ChannelOption.SO_BACKLOG, 1024)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            channel.pipeline().addLast(sslContext.newHandler(channel.alloc()));
                            channel.pipeline().addLast(new AlpnHandler());
                        }
                    });
            serverChannel = bootstrap.bind(properties.http().port()).sync().channel();
            running = true;
            log.info("data plane (TLS/ALPN, HTTP/1.1 + HTTP/2) listening on https://0.0.0.0:{}",
                    properties.http().port());
        } catch (Exception e) {
            stop();
            throw new IllegalStateException("cannot start HTTP/1.1+HTTP/2 frontend on port "
                    + properties.http().port(), e);
        }
    }

    @Override
    public synchronized void stop() {
        running = false;
        if (serverChannel != null) {
            serverChannel.close();
            serverChannel = null;
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS);
            bossGroup = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS);
            workerGroup = null;
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return 100;
    }

    private final class AlpnHandler extends ApplicationProtocolNegotiationHandler {

        private AlpnHandler() {
            super(ApplicationProtocolNames.HTTP_1_1);
        }

        @Override
        protected void configurePipeline(ChannelHandlerContext ctx, String protocol) {
            int maxBodyBytes = properties.http().maxBodyBytes();
            if (ApplicationProtocolNames.HTTP_2.equals(protocol)) {
                Http2FrameCodec frameCodec = Http2FrameCodecBuilder.forServer()
                        .initialSettings(new Http2Settings().maxConcurrentStreams(1024))
                        .build();
                ctx.pipeline().addLast(frameCodec);
                ctx.pipeline().addLast(new Http2MultiplexHandler(new ChannelInitializer<Http2StreamChannel>() {
                    @Override
                    protected void initChannel(Http2StreamChannel stream) {
                        stream.pipeline().addLast(new Http2StreamFrameToHttpObjectCodec(true));
                        stream.pipeline().addLast(new HttpObjectAggregator(maxBodyBytes));
                        stream.pipeline().addLast(handlers.create(Protocol.HTTP_2));
                    }
                }));
                return;
            }
            if (ApplicationProtocolNames.HTTP_1_1.equals(protocol)) {
                ctx.pipeline().addLast(new HttpServerCodec());
                ctx.pipeline().addLast(new HttpObjectAggregator(maxBodyBytes));
                ctx.pipeline().addLast(handlers.create(Protocol.HTTP_1_1));
                return;
            }
            throw new IllegalStateException("unsupported ALPN protocol: " + protocol);
        }
    }
}
