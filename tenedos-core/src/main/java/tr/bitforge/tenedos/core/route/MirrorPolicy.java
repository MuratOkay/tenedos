package tr.bitforge.tenedos.core.route;


/**
 * Live traffic mirroring policy. Mirrored requests are fire-and-forget: they never influence the
 * primary response, and a bounded queue drops them rather than applying backpressure.
 *
 * @param enabled    master switch
 * @param percentage share of requests to mirror (0..100)
 * @param clusterId  destination cluster; defaults to the route's own cluster when null
 * @param headerName request header that can force ({@code true}) or suppress ({@code false}) mirroring
 */
public record MirrorPolicy(boolean enabled, double percentage, String clusterId, String headerName) {

    public MirrorPolicy {
        if (percentage < 0 || percentage > 100) {
            throw new IllegalArgumentException("mirror percentage must be in [0,100]");
        }
        if (headerName == null || headerName.isBlank()) {
            headerName = "x-tenedos-mirror";
        }
    }

    public static MirrorPolicy disabled() {
        return new MirrorPolicy(false, 0, null, "x-tenedos-mirror");
    }

    public static MirrorPolicy percent(double percentage) {
        return new MirrorPolicy(true, percentage, null, "x-tenedos-mirror");
    }

    /** @return {@code TRUE}/{@code FALSE} when the header forces a decision, otherwise {@code null}. */
    public Boolean headerOverride(String headerValue) {
        if (headerValue == null) {
            return null;
        }
        return switch (headerValue.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "true", "1", "on", "force" -> Boolean.TRUE;
            case "false", "0", "off", "none" -> Boolean.FALSE;
            default -> null;
        };
    }
}
