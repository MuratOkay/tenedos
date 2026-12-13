package tr.bitforge.tenedos.core.engine;

import tr.bitforge.tenedos.core.breaker.CircuitBreaker;
import tr.bitforge.tenedos.core.limit.ConcurrencyLimiter;

/** The limiter slots an attempt owns. Shed attempts own nothing. */
record Permits(
        ConcurrencyLimiter route,
        ConcurrencyLimiter global,
        ConcurrencyLimiter cluster,
        CircuitBreaker.Permit breaker) {

    static final Permits NONE = new Permits(null, null, null, null);
}
