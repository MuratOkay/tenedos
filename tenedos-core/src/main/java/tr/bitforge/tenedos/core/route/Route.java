package tr.bitforge.tenedos.core.route;

import java.util.Locale;

/**
 * A routing rule: optional host match plus a longest-prefix path match.
 * A route points at a cluster and carries the per-route {@link RoutePolicy}.
 */
public record Route(String id, String host, String pathPrefix, String clusterId, RoutePolicy policy) {

    public Route {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("route id required");
        }
        if (clusterId == null || clusterId.isBlank()) {
            throw new IllegalArgumentException("route " + id + " needs a cluster");
        }
        host = normalizeHost(host);
        pathPrefix = normalizePrefix(pathPrefix);
        policy = policy == null ? RoutePolicy.defaults(64) : policy;
    }

    public boolean matches(String requestHost, String path) {
        if (host != null && !host.equals(normalizeHost(requestHost))) {
            return false;
        }
        if ("/".equals(pathPrefix)) {
            return true;
        }
        return path.equals(pathPrefix) || path.startsWith(pathPrefix + "/");
    }

    /** Host-specific routes win over wildcard routes; longer prefixes win over shorter ones. */
    public int precedence() {
        return (host == null ? 0 : 10_000) + pathPrefix.length();
    }

    private static String normalizeHost(String raw) {
        if (raw == null || raw.isBlank() || "*".equals(raw.trim())) {
            return null;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        int colon = value.lastIndexOf(':');
        if (colon > 0 && value.indexOf(']') < colon) {
            value = value.substring(0, colon);
        }
        return value;
    }

    private static String normalizePrefix(String raw) {
        if (raw == null || raw.isBlank()) {
            return "/";
        }
        String value = raw.trim();
        if (!value.startsWith("/")) {
            value = "/" + value;
        }
        while (value.length() > 1 && value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }
}
