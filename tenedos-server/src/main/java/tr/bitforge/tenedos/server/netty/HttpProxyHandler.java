package tr.bitforge.tenedos.server.netty;

import tr.bitforge.tenedos.core.FailureKind;
import tr.bitforge.tenedos.core.Priority;
import tr.bitforge.tenedos.core.Protocol;
import tr.bitforge.tenedos.core.ShedReason;
import tr.bitforge.tenedos.core.engine.AdaptiveEngine;
import tr.bitforge.tenedos.core.engine.Attempt;
import tr.bitforge.tenedos.core.engine.ProxyRequest;
import tr.bitforge.tenedos.server.upstream.ProxyHeaders;
import tr.bitforge.tenedos.server.upstream.UpstreamClient;
import tr.bitforge.tenedos.server.upstream.UpstreamResponse;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;

/**
 * The single HTTP data-plane handler shared by HTTP/1.1, HTTP/2 streams and HTTP/3 request streams
 * (the H3 codec translates frames to {@code HttpObject}s).
 *
 * <p>Responsibilities: build a {@link ProxyRequest}, ask the engine for an {@link Attempt}, relay
 * the complete request upstream, stream the response back with backpressure, and turn shed/error
 * decisions into protocol-correct responses.</p>
 */
public final class HttpProxyHandler extends ChannelInboundHandlerAdapter {

    private static final Logger log = LoggerFactory.getLogger(HttpProxyHandler.class);
    private static final int CHUNK_SIZE = 16 * 1024;

    private final AdaptiveEngine engine;
    private final UpstreamClient upstream;
    private final MirrorDispatcher mirror;
    private final ExecutorService bodyExecutor;
    private final Protocol protocol;
    private final boolean advertiseH3;
    private final int h3Port;

    public HttpProxyHandler(AdaptiveEngine engine, UpstreamClient upstream, MirrorDispatcher mirror,
                            ExecutorService bodyExecutor, Protocol protocol, boolean advertiseH3,
                            int h3Port) {
        this.engine = engine;
        this.upstream = upstream;
        this.mirror = mirror;
        this.bodyExecutor = bodyExecutor;
        this.protocol = protocol;
        this.advertiseH3 = advertiseH3;
        this.h3Port = h3Port;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (!(msg instanceof FullHttpRequest request)) {
            ReferenceCountUtil.release(msg);
            return;
        }
        try {
            handle(ctx, request);
        } catch (RuntimeException e) {
            log.warn("cannot proxy request", e);
            writeSimple(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, "proxy error");
        } finally {
            request.release();
        }
    }

    private void handle(ChannelHandlerContext ctx, FullHttpRequest request) {
        String host = request.headers().get(HttpHeaderNames.HOST);
        log.debug("{} {} {} host={}", protocol, request.method(), request.uri(), host);
        String requestId = request.headers().get("x-request-id");
        if (requestId == null || requestId.isBlank()) {
            requestId = UUID.randomUUID().toString();
        }
        Priority priority = Priority.fromHeader(request.headers().get("x-tenedos-priority"));
        ProxyRequest proxyRequest = ProxyRequest.http(host, request.uri(), request.method().name(),
                priority, protocol, requestId, request.headers().get("x-tenedos-mirror"));

        Attempt attempt = engine.begin(proxyRequest);
        if (attempt.noRoute()) {
            attempt.close();
            writeSimple(ctx, HttpResponseStatus.NOT_FOUND, "no route for " + request.uri());
            return;
        }
        if (attempt.shed()) {
            writeShed(ctx, attempt);
            return;
        }

        Map<String, List<String>> headers = ProxyHeaders.requestHeaders(request.headers());
        annotateForwardingHeaders(ctx, headers, host);
        PreparedRequest prepared = new PreparedRequest(proxyRequest, request.method().name(), headers,
                ByteBufUtil.getBytes(request.content()));
        Duration timeout = Duration.ofMillis(attempt.route().policy().requestTimeoutMillis());

        if (attempt.mirror()) {
            attempt.recordMirror(mirror.dispatch(attempt, prepared, timeout));
        }
        send(ctx, attempt, prepared, timeout);
    }

    private void annotateForwardingHeaders(ChannelHandlerContext ctx, Map<String, List<String>> headers,
                                           String host) {
        headers.computeIfAbsent("x-forwarded-proto", key -> new ArrayList<>()).add("https");
        if (host != null) {
            headers.computeIfAbsent("x-forwarded-host", key -> new ArrayList<>()).add(host);
        }
        if (ctx.channel().remoteAddress() instanceof InetSocketAddress remote) {
            headers.computeIfAbsent("x-forwarded-for", key -> new ArrayList<>())
                    .add(remote.getAddress().getHostAddress());
        }
    }

    private void send(ChannelHandlerContext ctx, Attempt attempt, PreparedRequest prepared, Duration timeout) {
        long startedAt = System.nanoTime();
        CompletableFuture<UpstreamResponse> future;
        try {
            future = upstream.send(attempt.endpoint().resolve(prepared.request().path()), prepared.method(),
                    prepared.headers(), prepared.body(), timeout, prepared.request().requestId(),
                    attempt.attemptNumber());
        } catch (RuntimeException e) {
            attempt.fail(FailureKind.PROTOCOL_ERROR, 0);
            writeSimple(ctx, HttpResponseStatus.BAD_GATEWAY, "cannot build upstream request");
            return;
        }
        future.whenComplete((response, error) -> {
            long rtt = System.nanoTime() - startedAt;
            if (error != null) {
                FailureKind kind = UpstreamClient.classify(error);
                attempt.fail(kind, rtt);
                Attempt retry = attempt.retry(kind);
                if (retry != null) {
                    if (retry.shed()) {
                        writeShed(ctx, retry);
                        return;
                    }
                    send(ctx, retry, prepared, timeout);
                    return;
                }
                log.debug("upstream {} failed: {}", attempt.endpoint().id(), error.toString());
                if (ctx.channel().isActive()) {
                    writeUpstreamError(ctx, kind);
                }
                return;
            }
            attempt.complete(response.status(), rtt);
            FailureKind statusFailure = FailureKind.fromHttpStatus(response.status());
            if (statusFailure != null && attempt.route().policy().retry().allows(statusFailure)) {
                Attempt retry = attempt.retry(statusFailure);
                if (retry != null) {
                    response.close();
                    if (retry.shed()) {
                        writeShed(ctx, retry);
                    } else {
                        send(ctx, retry, prepared, timeout);
                    }
                    return;
                }
            }
            relay(ctx, response, prepared, attempt);
        });
    }

    private void relay(ChannelHandlerContext ctx, UpstreamResponse response, PreparedRequest prepared,
                       Attempt attempt) {
        ctx.executor().execute(() -> {
            if (!ctx.channel().isActive()) {
                response.close();
                return;
            }
            boolean headRequest = "HEAD".equals(prepared.method());
            boolean bodyless = headRequest || response.status() == 204 || response.status() == 304;
            long length = response.contentLength();

            HttpResponse responseHead = new DefaultHttpResponse(HttpVersion.HTTP_1_1,
                    HttpResponseStatus.valueOf(response.status()));
            ProxyHeaders.copyResponseHeaders(responseHead.headers(), response.headers());
            responseHead.headers().set("x-tenedos-endpoint", attempt.endpoint().id());
            responseHead.headers().set("x-tenedos-attempt", Integer.toString(attempt.attemptNumber()));
            responseHead.headers().set("x-request-id", prepared.request().requestId());
            if (advertiseH3) {
                responseHead.headers().set("alt-svc", "h3=\":" + h3Port + "\"; ma=86400");
            }
            if (length >= 0) {
                HttpUtil.setContentLength(responseHead, length);
            } else if (!bodyless && protocol != Protocol.HTTP_2 && protocol != Protocol.HTTP_3) {
                HttpUtil.setTransferEncodingChunked(responseHead, true);
            }

            ctx.writeAndFlush(responseHead);
            if (bodyless) {
                response.close();
                ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
                return;
            }
            pumpBody(ctx, response);
        });
    }

    /** Streams the upstream body on a virtual thread, waiting on each write for backpressure. */
    private void pumpBody(ChannelHandlerContext ctx, UpstreamResponse response) {
        bodyExecutor.execute(() -> {
            try (InputStream input = response.body()) {
                byte[] buffer = new byte[CHUNK_SIZE];
                int read;
                while (ctx.channel().isActive() && (read = input.read(buffer)) != -1) {
                    ByteBuf content = ctx.alloc().buffer(read);
                    content.writeBytes(buffer, 0, read);
                    ctx.writeAndFlush(new DefaultHttpContent(content)).sync();
                }
                if (ctx.channel().isActive()) {
                    ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT).sync();
                }
            } catch (Exception e) {
                log.debug("response body relay aborted: {}", e.toString());
                response.close();
                if (ctx.channel().isActive()) {
                    ctx.close();
                }
            }
        });
    }

    private void writeShed(ChannelHandlerContext ctx, Attempt attempt) {
        ShedReason reason = attempt.shedReason();
        String json = "{\"error\":\"load_shed\",\"reason\":\"" + reason.name().toLowerCase()
                + "\",\"message\":\"" + reason.description() + "\"}";
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                HttpResponseStatus.valueOf(reason.httpStatus()),
                Unpooled.copiedBuffer(json, StandardCharsets.UTF_8));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=utf-8");
        response.headers().set("retry-after", "1");
        response.headers().set("x-tenedos-shed", reason.name().toLowerCase());
        if (attempt.route() != null) {
            response.headers().set("x-tenedos-route", attempt.route().id());
        }
        HttpUtil.setContentLength(response, response.content().readableBytes());
        ctx.writeAndFlush(response);
    }

    private void writeUpstreamError(ChannelHandlerContext ctx, FailureKind kind) {
        HttpResponseStatus status = kind == FailureKind.TIMEOUT
                ? HttpResponseStatus.GATEWAY_TIMEOUT
                : HttpResponseStatus.BAD_GATEWAY;
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status,
                Unpooled.copiedBuffer("{\"error\":\"upstream_unavailable\"}", StandardCharsets.UTF_8));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=utf-8");
        response.headers().set("x-tenedos-error", kind.name().toLowerCase());
        HttpUtil.setContentLength(response, response.content().readableBytes());
        ctx.writeAndFlush(response);
    }

    private void writeSimple(ChannelHandlerContext ctx, HttpResponseStatus status, String message) {
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status,
                Unpooled.copiedBuffer(message, StandardCharsets.UTF_8));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=utf-8");
        HttpUtil.setContentLength(response, response.content().readableBytes());
        ctx.writeAndFlush(response);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.debug("data-plane channel error on {}", protocol, cause);
        ctx.close();
    }
}
