package tr.bitforge.tenedos.core.cluster;

import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/** A single upstream host. Owns only traffic counters; health policy lives in the cluster. */
public final class Endpoint {

    private final String id;
    private final URI baseUri;
    private final double weight;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final LongAdder requests = new LongAdder();
    private final LongAdder failures = new LongAdder();
    private volatile double ewmaRttNanos = -1;
    private volatile boolean healthy = true;

    public Endpoint(String id, URI baseUri, double weight) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("endpoint id required");
        }
        if (baseUri == null || baseUri.getScheme() == null || baseUri.getHost() == null) {
            throw new IllegalArgumentException("absolute http(s) base URI required: " + baseUri);
        }
        if (weight <= 0) {
            throw new IllegalArgumentException("weight must be > 0");
        }
        this.id = id;
        this.baseUri = baseUri;
        this.weight = weight;
    }

    public String id() {
        return id;
    }

    public URI baseUri() {
        return baseUri;
    }

    public double weight() {
        return weight;
    }

    public int inFlight() {
        return inFlight.get();
    }

    public double ewmaRttNanos() {
        return ewmaRttNanos;
    }

    public boolean healthy() {
        return healthy;
    }

    public void setHealthy(boolean healthy) {
        this.healthy = healthy;
    }

    public long requests() {
        return requests.sum();
    }

    public long failures() {
        return failures.sum();
    }

    public void onRequestStart() {
        inFlight.incrementAndGet();
        requests.increment();
    }

    public void onSuccess(long rttNanos) {
        inFlight.decrementAndGet();
        double previous = ewmaRttNanos;
        ewmaRttNanos = previous <= 0 ? rttNanos : previous * 0.8 + rttNanos * 0.2;
    }

    public void onFailure() {
        inFlight.decrementAndGet();
        failures.increment();
    }

    public void onAbort() {
        inFlight.decrementAndGet();
    }

    /** Resolves an origin-form path (with optional query) against this endpoint's base URI. */
    public URI resolve(String pathAndQuery) {
        String base = baseUri.toString();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        String path = pathAndQuery.startsWith("/") ? pathAndQuery : "/" + pathAndQuery;
        return URI.create(base + path);
    }

    @Override
    public String toString() {
        return id + "=" + baseUri;
    }
}
