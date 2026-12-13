package tr.bitforge.tenedos.core.engine;

import tr.bitforge.tenedos.core.Priority;
import tr.bitforge.tenedos.core.Protocol;

import java.util.Locale;

/**
 * Transport-neutral description of one client request.
 *
 * @param host        Host / :authority (port stripped during route matching)
 * @param path        origin-form path including the query string
 * @param method      HTTP method; for gRPC this is always POST and the path is {@code /service/method}
 * @param idempotent  whether a failed attempt may be replayed on another host
 * @param mirrorHeader value of the mirror-control header, if present
 */
public record ProxyRequest(
        String host,
        String path,
        String method,
        Priority priority,
        boolean idempotent,
        Protocol protocol,
        String requestId,
        String mirrorHeader) {

    public ProxyRequest {
        host = host == null ? "" : host;
        path = (path == null || path.isBlank()) ? "/" : path;
        method = method == null ? "GET" : method.toUpperCase(Locale.ROOT);
        priority = priority == null ? Priority.DEFAULT : priority;
        protocol = protocol == null ? Protocol.HTTP_1_1 : protocol;
        requestId = requestId == null ? "" : requestId;
    }

    public static ProxyRequest http(String host, String path, String method, Priority priority,
                                    Protocol protocol, String requestId, String mirrorHeader) {
        return new ProxyRequest(host, path, method, priority, isIdempotent(method), protocol,
                requestId, mirrorHeader);
    }

    public static ProxyRequest grpc(String host, String path, Priority priority, String requestId) {
        // gRPC calls are never replayed: a unary call may have partially executed, and streaming
        // methods cannot be resumed anyway.
        return new ProxyRequest(host, path, "POST", priority, false, Protocol.GRPC, requestId, null);
    }

    public static boolean isIdempotent(String method) {
        return switch (method == null ? "" : method.toUpperCase(Locale.ROOT)) {
            case "GET", "HEAD", "OPTIONS", "TRACE", "PUT", "DELETE" -> true;
            default -> false;
        };
    }

    public String pathOnly() {
        int query = path.indexOf('?');
        return query < 0 ? path : path.substring(0, query);
    }
}
