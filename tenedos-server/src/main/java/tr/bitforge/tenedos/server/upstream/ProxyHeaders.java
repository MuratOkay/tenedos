package tr.bitforge.tenedos.server.upstream;

import io.netty.handler.codec.http.HttpHeaders;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Header hygiene for an L7 proxy: strip hop-by-hop and proxy-internal headers. */
public final class ProxyHeaders {

    private static final Set<String> HOP_BY_HOP = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade", "host", "content-length", "expect");

    private ProxyHeaders() {
    }

    public static boolean forwardableRequestHeader(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return !lower.startsWith(":") && !HOP_BY_HOP.contains(lower) && !lower.startsWith("x-tenedos-");
    }

    /** Header hygiene for an already-sanitised request (e.g. shadow traffic with its own marker). */
    public static boolean forwardableHeader(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return !lower.startsWith(":") && !HOP_BY_HOP.contains(lower);
    }

    public static Map<String, List<String>> requestHeaders(HttpHeaders source) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : source) {
            if (forwardableRequestHeader(entry.getKey())) {
                result.computeIfAbsent(entry.getKey(), key -> new ArrayList<>()).add(entry.getValue());
            }
        }
        return result;
    }

    public static boolean forwardableResponseHeader(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return !HOP_BY_HOP.contains(lower) && !lower.equals("content-length") && !lower.startsWith(":");
    }

    public static void copyResponseHeaders(HttpHeaders target, Map<String, List<String>> source) {
        source.forEach((name, values) -> {
            if (forwardableResponseHeader(name)) {
                values.forEach(value -> target.add(name, value));
            }
        });
    }

    public static long contentLength(Map<String, List<String>> headers) {
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey().equalsIgnoreCase("content-length") && !entry.getValue().isEmpty()) {
                try {
                    return Long.parseLong(entry.getValue().get(0).trim());
                } catch (NumberFormatException ignored) {
                    return -1;
                }
            }
        }
        return -1;
    }
}
