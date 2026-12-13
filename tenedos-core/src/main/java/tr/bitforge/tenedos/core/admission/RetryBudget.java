package tr.bitforge.tenedos.core.admission;

/**
 * Token bucket that pays for retries with successful traffic, in the spirit of Envoy's retry
 * budget: retries are capped at a small ratio of real requests so a broken upstream cannot be
 * amplified into a retry storm.
 */
public final class RetryBudget {

    private final double ratio;
    private final double maxTokens;
    private double tokens;

    public RetryBudget(double ratio, int maxTokens) {
        if (ratio <= 0 || ratio > 1) {
            throw new IllegalArgumentException("ratio must be in (0,1]");
        }
        if (maxTokens < 1) {
            throw new IllegalArgumentException("maxTokens must be >= 1");
        }
        this.ratio = ratio;
        this.maxTokens = maxTokens;
        this.tokens = Math.min(3, maxTokens);
    }

    public synchronized boolean tryConsume() {
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return true;
        }
        return false;
    }

    public synchronized void recordSuccess() {
        tokens = Math.min(maxTokens, tokens + ratio);
    }

    public synchronized double tokens() {
        return tokens;
    }
}
