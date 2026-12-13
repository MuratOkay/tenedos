package tr.bitforge.tenedos.server.support;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.incubator.codec.http3.Http3;
import io.netty.incubator.codec.http3.Http3ClientConnectionHandler;
import io.netty.incubator.codec.http3.Http3FrameToHttpObjectCodec;
import io.netty.incubator.codec.http3.Http3RequestStreamInitializer;
import io.netty.incubator.codec.quic.QuicChannel;
import io.netty.incubator.codec.quic.QuicSslContext;
import io.netty.incubator.codec.quic.QuicSslContextBuilder;
import io.netty.incubator.codec.quic.QuicStreamChannel;
import io.netty.util.concurrent.DefaultThreadFactory;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Minimal HTTP/3 client (Netty incubator codec) used to prove the UDP data plane works. */
public final class H3Client implements AutoCloseable {

    public record Response(int status, String body, Map<String, String> headers) {
    }

    private final String host;
    private final int port;
    private final EventLoopGroup group;
    private final Channel datagramChannel;
    private final QuicChannel quicChannel;

    private H3Client(String host, int port, EventLoopGroup group, Channel datagramChannel,
                     QuicChannel quicChannel) {
        this.host = host;
        this.port = port;
        this.group = group;
        this.datagramChannel = datagramChannel;
        this.quicChannel = quicChannel;
    }

    public static H3Client connect(String host, int port) throws Exception {
        QuicSslContext sslContext = QuicSslContextBuilder.forClient()
                .trustManager(io.netty.handler.ssl.util.InsecureTrustManagerFactory.INSTANCE)
                .applicationProtocols(Http3.supportedApplicationProtocols())
                .build();
        ChannelHandler codec = Http3.newQuicClientCodecBuilder()
                .sslContext(sslContext)
                .maxIdleTimeout(10_000, TimeUnit.MILLISECONDS)
                .initialMaxData(10_000_000)
                .initialMaxStreamDataBidirectionalLocal(1_000_000)
                .initialMaxStreamDataBidirectionalRemote(1_000_000)
                .initialMaxStreamsBidirectional(100)
                .build();
        EventLoopGroup group = new NioEventLoopGroup(1, new DefaultThreadFactory("h3-test"));
        Channel datagram = new Bootstrap()
                .group(group)
                .channel(NioDatagramChannel.class)
                .handler(codec)
                .bind(0).sync().channel();
        QuicChannel quic = QuicChannel.newBootstrap(datagram)
                .handler(new Http3ClientConnectionHandler())
                .remoteAddress(new InetSocketAddress(host, port))
                .connect().get(10, TimeUnit.SECONDS);
        return new H3Client(host, port, group, datagram, quic);
    }

    public Response get(String path) throws Exception {
        CompletableFuture<Response> future = new CompletableFuture<>();
        QuicStreamChannel stream = Http3.newRequestStream(quicChannel,
                new Http3RequestStreamInitializer() {
                    @Override
                    protected void initRequestStream(QuicStreamChannel channel) {
                        channel.pipeline().addLast(new Http3FrameToHttpObjectCodec(false));
                        channel.pipeline().addLast(new HttpObjectAggregator(1 << 20));
                        channel.pipeline().addLast(new SimpleChannelInboundHandler<FullHttpResponse>() {
                            @Override
                            protected void channelRead0(ChannelHandlerContext ctx, FullHttpResponse message) {
                                Map<String, String> headers = new LinkedHashMap<>();
                                message.headers().forEach(entry ->
                                        headers.putIfAbsent(entry.getKey(), entry.getValue()));
                                future.complete(new Response(message.status().code(),
                                        message.content().toString(StandardCharsets.UTF_8), headers));
                            }

                            @Override
                            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                future.completeExceptionally(cause);
                            }
                        });
                    }
                }).get(5, TimeUnit.SECONDS);

        FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, path);
        request.headers().set(HttpHeaderNames.HOST, host + ":" + port);
        stream.writeAndFlush(request).sync();

        Response response = future.get(10, TimeUnit.SECONDS);
        stream.close();
        return response;
    }

    @Override
    public void close() {
        quicChannel.close();
        datagramChannel.close();
        group.shutdownGracefully(0, 2, TimeUnit.SECONDS);
    }
}
