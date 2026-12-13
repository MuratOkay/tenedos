package tr.bitforge.tenedos.core.limit;

/**
 * Concurrency limiter contract shared by all algorithms.
 *
 * <p>Callers must follow the lifecycle exactly:
 * {@code tryAcquire()} then exactly one of {@link #onSuccess(long)}, {@link #onFailure()} or
 * {@link #releaseAborted()}. A rejected acquisition must call {@link #onDrop()} to feed the
 * backoff signal.</p>
 */
public interface ConcurrencyLimiter {

    String name();

    /** Attempts to take one concurrency slot. */
    boolean tryAcquire();

    /**
     * Attempts to take a slot while the caller is allowed to reach a different ceiling than the
     * limiter's own limit (e.g. high-priority overshoot). Implementations must never exceed the
     * limiter's {@code maxLimit}.
     */
    boolean tryAcquire(int ceiling);

    /** Releases the slot and reports a successful response with its round-trip time. */
    void onSuccess(long rttNanos);

    /** Releases the slot and signals an upstream error (a "drop" for the gradient). */
    void onFailure();

    /** Signals a request this limiter rejected. No slot was taken. */
    void onDrop();

    /** Releases a slot without feeding a latency sample (request cancelled). */
    void releaseAborted();

    int limit();

    int inFlight();

    /** Forces a limit (admin tooling). Adaptive algorithms may adjust it again on the next sample. */
    void forceLimit(int limit);

    LimiterSnapshot snapshot();
}
