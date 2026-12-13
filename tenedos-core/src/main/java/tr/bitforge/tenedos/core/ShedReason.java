package tr.bitforge.tenedos.core;

/**
 * Why a request never reached an upstream. Each reason maps to an HTTP status and a
 * gRPC status so both transports shed with protocol-correct semantics.
 */
public enum ShedReason {

    ROUTE_CONCURRENCY(503, "RESOURCE_EXHAUSTED", "route concurrency limit reached"),
    CLUSTER_CONCURRENCY(503, "RESOURCE_EXHAUSTED", "adaptive cluster limit reached"),
    GLOBAL_CONCURRENCY(503, "RESOURCE_EXHAUSTED", "proxy-wide concurrency limit reached"),
    LOW_PRIORITY_SHED(503, "RESOURCE_EXHAUSTED", "low priority request shed to protect the route"),
    CIRCUIT_OPEN(503, "UNAVAILABLE", "circuit breaker open"),
    NO_HEALTHY_ENDPOINTS(503, "UNAVAILABLE", "no healthy upstream endpoints"),
    NO_CLUSTER(500, "INTERNAL", "route points at an unknown cluster");

    private final int httpStatus;
    private final String grpcStatus;
    private final String description;

    ShedReason(int httpStatus, String grpcStatus, String description) {
        this.httpStatus = httpStatus;
        this.grpcStatus = grpcStatus;
        this.description = description;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String grpcStatusName() {
        return grpcStatus;
    }

    public String description() {
        return description;
    }
}
