package tr.bitforge.tenedos.core.engine;

import tr.bitforge.tenedos.core.limit.LimiterSnapshot;

/** Per-route counters and limiter state for the admin API. */
public record RouteSnapshot(
        String id,
        String cluster,
        String match,
        int maxConcurrency,
        LimiterSnapshot limiter,
        long attempts,
        long sheds,
        long retries,
        long mirrored) {
}
