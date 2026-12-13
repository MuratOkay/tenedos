package tr.bitforge.tenedos.core.outlier;

/**
 * Outlier ejection policy, modelled on Envoy's consecutive-failure detector.
 *
 * @param consecutive5xx               consecutive 5xx responses that eject a host
 * @param consecutiveGatewayFailures   consecutive 502/503/504 responses that eject a host
 * @param consecutiveLocalOriginFailures consecutive connect/timeout/protocol failures that eject a host
 * @param baseEjectionNanos            first ejection duration; doubles per re-ejection
 * @param maxEjectionNanos             ceiling for the exponential ejection backoff
 * @param maxEjectionPercent           never eject more than this share of the cluster (0..1)
 * @param healthyPanicThreshold        never eject below this share of selectable hosts (0..1)
 * @param successfulProbesToRecover    consecutive successful probe requests required to clear an ejection
 * @param maxProbeConcurrency          concurrent requests allowed while a recovered host is being probed
 */
public record OutlierConfig(
        int consecutive5xx,
        int consecutiveGatewayFailures,
        int consecutiveLocalOriginFailures,
        long baseEjectionNanos,
        long maxEjectionNanos,
        double maxEjectionPercent,
        double healthyPanicThreshold,
        int successfulProbesToRecover,
        int maxProbeConcurrency) {

    public OutlierConfig {
        if (consecutive5xx < 1 || consecutiveGatewayFailures < 1 || consecutiveLocalOriginFailures < 1) {
            throw new IllegalArgumentException("consecutive thresholds must be >= 1");
        }
        if (baseEjectionNanos <= 0 || maxEjectionNanos < baseEjectionNanos) {
            throw new IllegalArgumentException("invalid ejection duration");
        }
        if (maxEjectionPercent <= 0 || maxEjectionPercent > 1) {
            throw new IllegalArgumentException("maxEjectionPercent must be in (0,1]");
        }
        if (healthyPanicThreshold < 0 || healthyPanicThreshold > 1) {
            throw new IllegalArgumentException("healthyPanicThreshold must be in [0,1]");
        }
        if (successfulProbesToRecover < 1 || maxProbeConcurrency < 1) {
            throw new IllegalArgumentException("invalid probe settings");
        }
    }

    public static OutlierConfig defaults() {
        return new OutlierConfig(
                5, 5, 3,
                30_000_000_000L, // 30s
                300_000_000_000L, // 5m
                0.5, 0.5, 3, 1);
    }
}
