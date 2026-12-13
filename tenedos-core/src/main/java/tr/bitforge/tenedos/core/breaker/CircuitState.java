package tr.bitforge.tenedos.core.breaker;

/** Circuit breaker states. */
public enum CircuitState {
    CLOSED,
    OPEN,
    HALF_OPEN;

    public boolean isOpen() {
        return this == OPEN;
    }

    public String tag() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
