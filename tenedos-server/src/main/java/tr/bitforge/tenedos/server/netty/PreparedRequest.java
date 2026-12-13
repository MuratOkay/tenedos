package tr.bitforge.tenedos.server.netty;

import tr.bitforge.tenedos.core.engine.ProxyRequest;

import java.util.List;
import java.util.Map;

/** Immutable snapshot of an inbound request, safe to hand to async workers. */
public record PreparedRequest(
        ProxyRequest request,
        String method,
        Map<String, List<String>> headers,
        byte[] body) {
}
