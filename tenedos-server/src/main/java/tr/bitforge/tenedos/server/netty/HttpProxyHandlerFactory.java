package tr.bitforge.tenedos.server.netty;

import tr.bitforge.tenedos.core.Protocol;
import tr.bitforge.tenedos.core.engine.AdaptiveEngine;
import tr.bitforge.tenedos.server.config.ProxyProperties;
import tr.bitforge.tenedos.server.upstream.UpstreamClient;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Creates one non-sharable {@link HttpProxyHandler} per HTTP/2 stream or HTTP/1.1 connection. */
@Component
public class HttpProxyHandlerFactory {

    private final AdaptiveEngine engine;
    private final UpstreamClient upstream;
    private final MirrorDispatcher mirror;
    private final ProxyProperties properties;
    private final ExecutorService bodyExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public HttpProxyHandlerFactory(AdaptiveEngine engine, UpstreamClient upstream,
                                   MirrorDispatcher mirror, ProxyProperties properties) {
        this.engine = engine;
        this.upstream = upstream;
        this.mirror = mirror;
        this.properties = properties;
    }

    public HttpProxyHandler create(Protocol protocol) {
        return new HttpProxyHandler(engine, upstream, mirror, bodyExecutor, protocol,
                properties.http3().enabled(), properties.http3().port());
    }

    @PreDestroy
    void shutdown() {
        bodyExecutor.shutdownNow();
    }
}
