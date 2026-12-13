package tr.bitforge.tenedos.core.limit;

/**
 * Tuning for {@link Gradient2Limiter}.
 *
 * @param initialLimit      starting concurrency
 * @param minLimit          floor, prevents collapse to zero
 * @param maxLimit          ceiling, protects the upstream from us
 * @param backoffRatio      multiplicative decrease applied on an explicit drop/error (0.9)
 * @param congestionRatio   RTT inflation vs. no-load RTT that counts as congestion (2.0)
 * @param congestionBackoff softer decrease when latency inflates without an error (0.95)
 * @param minGradient       lower clamp for the gradient (0.5)
 * @param queueSize         additive term: the number of requests we are willing to queue
 * @param shortWindow       short RTT window used for the gradient
 * @param longWindow        long RTT window; its minimum is the no-load baseline
 */
public record Gradient2Config(
        int initialLimit,
        int minLimit,
        int maxLimit,
        double backoffRatio,
        double congestionRatio,
        double congestionBackoff,
        double minGradient,
        int queueSize,
        Window shortWindow,
        Window longWindow) {

    public record Window(int capacity, long millis) {
        public Window {
            if (capacity < 2 || millis <= 0) {
                throw new IllegalArgumentException("invalid window");
            }
        }
    }

    public static Gradient2Config defaults() {
        return new Gradient2Config(
                16, 8, 512,
                0.9, 2.0, 0.95, 0.5, 4,
                new Window(256, 1_000),
                new Window(2_048, 10_000));
    }

    public Gradient2Config {
        if (initialLimit < 1 || minLimit < 1 || maxLimit < minLimit) {
            throw new IllegalArgumentException("invalid limits");
        }
        if (backoffRatio <= 0 || backoffRatio >= 1) {
            throw new IllegalArgumentException("backoffRatio must be in (0,1)");
        }
        if (congestionRatio <= 1 || congestionBackoff <= 0 || congestionBackoff >= 1) {
            throw new IllegalArgumentException("invalid congestion settings");
        }
        if (minGradient < 0 || minGradient >= 1) {
            throw new IllegalArgumentException("minGradient must be in [0,1)");
        }
        if (queueSize < 0) {
            throw new IllegalArgumentException("queueSize must be >= 0");
        }
    }
}
