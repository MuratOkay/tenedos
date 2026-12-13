package tr.bitforge.tenedos.core.route;

import tr.bitforge.tenedos.core.FailureKind;

import java.util.Set;

/**
 * Retry policy. Retries are only issued for failures that prove the attempt never produced a
 * response, are gated on idempotency, and are paid for from a {@link tr.bitforge.tenedos.core.admission.RetryBudget}
 * so that a failing upstream cannot be amplified by retry storms.
 */
public record RetryPolicy(
        boolean enabled,
        int maxAttempts,
        double tokenRatio,
        int maxTokens,
        Set<FailureKind> retryOn) {

    public RetryPolicy {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }
        if (tokenRatio <= 0 || tokenRatio > 1) {
            throw new IllegalArgumentException("tokenRatio must be in (0,1]");
        }
        if (maxTokens < 1) {
            throw new IllegalArgumentException("maxTokens must be >= 1");
        }
        retryOn = retryOn == null ? Set.of() : Set.copyOf(retryOn);
    }

    public static RetryPolicy disabled() {
        return new RetryPolicy(false, 1, 0.2, 10, Set.of());
    }

    public static RetryPolicy defaults() {
        return new RetryPolicy(true, 2, 0.2, 10,
                Set.of(FailureKind.CONNECT_FAILURE, FailureKind.TIMEOUT, FailureKind.PROTOCOL_ERROR));
    }

    public boolean allows(FailureKind kind) {
        return enabled && retryOn.contains(kind);
    }
}
