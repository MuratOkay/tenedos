package tr.bitforge.tenedos.core;

/**
 * Classification of an upstream attempt outcome. The classification drives three independent
 * feedback loops: the adaptive concurrency limiter, the circuit breaker and outlier ejection.
 */
public enum FailureKind {

    /** TCP/TLS/h2 connection could not be established. */
    CONNECT_FAILURE,
    /** The upstream did not answer inside the request budget. */
    TIMEOUT,
    /** Upstream answered with a 5xx status. */
    HTTP_5XX,
    /** Upstream answered with 429 (treated as overload for the breaker, not as host failure). */
    HTTP_429,
    /** Malformed response, reset stream or other protocol violation. */
    PROTOCOL_ERROR,
    /** 4xx. Not the endpoint's fault; must never count towards ejection. */
    CLIENT_ERROR;

    public boolean isEndpointFault() {
        return this == CONNECT_FAILURE || this == TIMEOUT || this == HTTP_5XX || this == PROTOCOL_ERROR;
    }

    public static FailureKind fromHttpStatus(int status) {
        if (status >= 500) {
            return HTTP_5XX;
        }
        if (status == 429) {
            return HTTP_429;
        }
        if (status >= 400) {
            return CLIENT_ERROR;
        }
        return null;
    }
}
