package tr.bitforge.tenedos.core.route;

/**
 * Per-route traffic policy.
 *
 * @param maxConcurrency      static, route-level request budget (protects a route's share)
 * @param lowPriorityFactor   share of the budget low-priority traffic may occupy before being shed
 * @param highPriorityBonus   overshoot high-priority traffic may use
 * @param requestTimeoutMillis per-attempt upstream timeout
 */
public record RoutePolicy(
        int maxConcurrency,
        double lowPriorityFactor,
        double highPriorityBonus,
        long requestTimeoutMillis,
        RetryPolicy retry,
        MirrorPolicy mirror) {

    public RoutePolicy {
        if (maxConcurrency < 1) {
            throw new IllegalArgumentException("maxConcurrency must be >= 1");
        }
        if (lowPriorityFactor <= 0 || lowPriorityFactor > 1) {
            throw new IllegalArgumentException("lowPriorityFactor must be in (0,1]");
        }
        if (highPriorityBonus < 1) {
            throw new IllegalArgumentException("highPriorityBonus must be >= 1");
        }
        if (requestTimeoutMillis < 1) {
            throw new IllegalArgumentException("requestTimeoutMillis must be >= 1");
        }
        retry = retry == null ? RetryPolicy.defaults() : retry;
        mirror = mirror == null ? MirrorPolicy.disabled() : mirror;
    }

    public static RoutePolicy defaults(int maxConcurrency) {
        return new RoutePolicy(maxConcurrency, 0.5, 1.25, 5_000,
                RetryPolicy.defaults(), MirrorPolicy.disabled());
    }
}
